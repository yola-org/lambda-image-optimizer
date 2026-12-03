package com.vestio.imageoptimizer;

import org.hibernate.SessionFactory;
import tools.jackson.databind.json.JsonMapper;

import org.hibernate.Session;

import com.vestio.common.entity.Notification;
import com.vestio.common.entity.enums.NotificationType;
import com.vestio.common.publisher.AppSyncEventsPublisher;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class ListingStatusUpdaterTest {
    private static ImageModeration moderation() {
        ImageModeration moderation = mock(ImageModeration.class);
        when(moderation.policyId()).thenReturn("listing-v1-80.0");
        return moderation;
    }

    @Test
    void publishesListingOnlyWhenEveryAssetIsReadyAndDoesNotDuplicateNotification() {
        var events = mock(org.springframework.context.ApplicationEventPublisher.class);
        UUID listingId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        Set<UUID> ready = new HashSet<>();
        ImageOptimizer optimizer = new ImageOptimizer(s3WithRenditions(listingId, ready), new ImageSettings("assets", "secret"), moderation());
        AppSyncEventsPublisher publisher = mock(AppSyncEventsPublisher.class);
        when(publisher.dispatchNotificationEvent(any())).thenReturn(CompletableFuture.completedFuture(null));
        try (SessionFactory factory = new Configuration().addAnnotatedClass(OptimizerListing.class).addAnnotatedClass(Notification.class)
                .setProperty("hibernate.connection.url", "jdbc:h2:mem:listing-optimizer;MODE=PostgreSQL")
                .setProperty("hibernate.hbm2ddl.auto", "create-drop").buildSessionFactory()) {
            factory.inTransaction(session -> {
                session.createNativeMutationQuery("CREATE TABLE users(id UUID PRIMARY KEY, email VARCHAR(255))").executeUpdate();
                session.createNativeMutationQuery("INSERT INTO users(id,email) VALUES (:id,'seller@example.com')").setParameter("id", userId).executeUpdate();
                session.createNativeMutationQuery("INSERT INTO listings(id,status,title,user_id) VALUES (:id,'AWAITING_ASSETS','My shirt',:userId)")
                        .setParameter("id", listingId).setParameter("userId", userId).executeUpdate();
                List<UUID> assets = List.of(first, second);
                for (int i = 0; i < assets.size(); i++) {
                    session.createNativeMutationQuery("INSERT INTO listing_asset_keys(listing_id,position,asset_key) VALUES (:id,:position,:asset)")
                            .setParameter("id", listingId).setParameter("position", i).setParameter("asset", assets.get(i)).executeUpdate();
                }
            });
            ready.add(first);
            factory.inTransaction(session -> update(session, optimizer, publisher, events, listingId));
            verifyNoInteractions(publisher, events);
            factory.inTransaction(session -> assertEquals("AWAITING_ASSETS",
                    session.createNativeQuery("SELECT status FROM listings", String.class).getSingleResult()));
            ready.add(second);
            when(publisher.dispatchNotificationEvent(any()))
                    .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("AppSync unavailable")))
                    .thenReturn(CompletableFuture.completedFuture(null));
            assertThrows(CompletionException.class, () -> factory.inTransaction(session -> update(session, optimizer, publisher, events, listingId)));
            factory.inTransaction(session -> {
                assertEquals("AWAITING_ASSETS", session.createNativeQuery("SELECT status FROM listings", String.class).getSingleResult());
                assertEquals(0L, session.createQuery("select count(n) from Notification n", Long.class).getSingleResult());
            });
            factory.inTransaction(session -> update(session, optimizer, publisher, events, listingId));
            factory.inTransaction(session -> update(session, optimizer, publisher, events, listingId));
            factory.inTransaction(session -> {
                assertEquals("AVAILABLE", session.createNativeQuery("SELECT status FROM listings", String.class).getSingleResult());
                Notification saved = session.createQuery("from Notification", Notification.class).getSingleResult();
                assertEquals(NotificationType.LISTING_PUBLISHED, saved.getType());
                assertEquals(listingId, saved.getListingId());
                assertEquals(userId, saved.getUserId());
                assertEquals(Map.of("listingTitle", "My shirt"), saved.getPayload());
            });
            var email = org.mockito.ArgumentCaptor.forClass(ListingPublishedEmail.class);
            verify(events).publishEvent(email.capture());
            assertEquals(listingId, email.getValue().listingId());
            assertEquals("seller@example.com", email.getValue().recipient());
            assertEquals("My shirt", email.getValue().title());
            factory.inTransaction(session -> assertEquals(
                    session.createQuery("from Notification", Notification.class).getSingleResult().getId(), email.getValue().deliveryId()));
            verify(publisher, times(2)).dispatchNotificationEvent(argThat(notification ->
                    notification.getType() == NotificationType.LISTING_PUBLISHED
                            && listingId.equals(notification.getListingId())));
        }
    }

    private static void update(Session session, ImageOptimizer optimizer, AppSyncEventsPublisher publisher, org.springframework.context.ApplicationEventPublisher events, UUID listingId) {
        NotificationRepository repository = mock(NotificationRepository.class);
        when(repository.saveAndFlush(any(Notification.class))).thenAnswer(invocation -> {
            Notification notification = invocation.getArgument(0);
            session.persist(notification);
            session.flush();
            return notification;
        });
        new ListingStatusUpdater(session, optimizer, new NotificationService(repository, JsonMapper.builder().build(), publisher), events).markAvailableWhenReady(listingId);
    }

    private static S3Client s3WithRenditions(UUID listingId, Set<UUID> readyAssets) {
        return (S3Client) Proxy.newProxyInstance(S3Client.class.getClassLoader(), new Class<?>[]{S3Client.class},
                (proxy, method, args) -> {
                    if (!method.getName().equals("headObject")) {
                        throw new UnsupportedOperationException(method.getName());
                    }
                    String key = ((HeadObjectRequest) args[0]).key();
                    if (readyAssets.stream().noneMatch(asset -> key.startsWith("listings/" + listingId + "/" + asset) && !key.substring(("listings/" + listingId + "/" + asset).length()).contains("/"))) {
                        throw NoSuchKeyException.builder().statusCode(404).build();
                    }
                    return HeadObjectResponse.builder().metadata(Map.of("source-key", key, ImageModeration.METADATA_KEY, "listing-v1-80.0")).build();
                });
    }
}
