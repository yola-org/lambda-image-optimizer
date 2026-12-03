package com.vestio.imageoptimizer;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.InvokeRequest;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ListingEmailServiceTest {
    @Test
    void directlyInvokesEmailLambdaWithPublicationIdAndEscapableTitle() throws Exception {
        var lambda = mock(LambdaClient.class);
        when(lambda.invoke(any(InvokeRequest.class))).thenReturn(InvokeResponse.builder().statusCode(202).build());
        var event = new ListingPublishedEmail(UUID.randomUUID(), "seller@example.com", UUID.randomUUID(), "Shirt <&>");
        new ListingEmailService(lambda, new ObjectMapper(), "email:live", true).published(event);
        var request = org.mockito.ArgumentCaptor.forClass(InvokeRequest.class);
        verify(lambda).invoke(request.capture());
        assertEquals("email:live", request.getValue().functionName());
        assertEquals("Event", request.getValue().invocationTypeAsString());
        var payload = new ObjectMapper().readTree(request.getValue().payload().asUtf8String());
        assertEquals("listing-published", payload.path("type").asText());
        assertEquals(event.deliveryId().toString(), payload.path("deliveryId").asText());
        assertEquals(event.title(), payload.path("listingTitle").asText());
    }

    @Test
    void invokesOnlyAfterPublicationCommitAndNeverOnRollback() {
        try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext(TransactionConfig.class)) {
            var lambda = context.getBean(LambdaClient.class);
            var transactions = new org.springframework.transaction.support.TransactionTemplate(
                    context.getBean(org.springframework.transaction.PlatformTransactionManager.class));
            var event = new ListingPublishedEmail(UUID.randomUUID(), "seller@example.com", UUID.randomUUID(), "Shirt");
            transactions.executeWithoutResult(status -> {
                context.publishEvent(event);
                verifyNoInteractions(lambda);
                status.setRollbackOnly();
            });
            context.publishEvent(event);
            verifyNoInteractions(lambda);
            transactions.executeWithoutResult(status -> {
                context.publishEvent(event);
                verifyNoInteractions(lambda);
            });
            verify(lambda).invoke(any(InvokeRequest.class));
        }
    }

    @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
    @org.springframework.transaction.annotation.EnableTransactionManagement
    static class TransactionConfig {
        @org.springframework.context.annotation.Bean
        LambdaClient lambda() {
            var lambda = mock(LambdaClient.class);
            when(lambda.invoke(any(InvokeRequest.class))).thenReturn(InvokeResponse.builder().statusCode(202).build());
            return lambda;
        }
        @org.springframework.context.annotation.Bean
        ListingEmailService email(LambdaClient lambda) {
            return new ListingEmailService(lambda, new ObjectMapper(), "email:live", true);
        }
        @org.springframework.context.annotation.Bean
        org.springframework.transaction.PlatformTransactionManager transactions() {
            return new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                    new org.springframework.jdbc.datasource.DriverManagerDataSource("jdbc:h2:mem:listingemail", "sa", ""));
        }
    }

    @Test
    void disabledDeliveryNeverInvokesAndFailureDoesNotFailPublication() {
        var lambda = mock(LambdaClient.class);
        var event = new ListingPublishedEmail(UUID.randomUUID(), "seller@example.com", UUID.randomUUID(), "Shirt");
        new ListingEmailService(lambda, new ObjectMapper(), "email:live", false).published(event);
        new ListingEmailService(lambda, new ObjectMapper(), "", true).published(event);
        verifyNoInteractions(lambda);
        when(lambda.invoke(any(InvokeRequest.class))).thenThrow(new IllegalStateException("unavailable"));
        assertDoesNotThrow(() -> new ListingEmailService(lambda, new ObjectMapper(), "email:live", true).published(event));
    }
}
