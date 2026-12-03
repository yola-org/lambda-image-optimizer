package com.vestio.imageoptimizer;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.Map;
import java.util.logging.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.event.TransactionalEventListener;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.InvocationType;
import software.amazon.awssdk.services.lambda.model.InvokeRequest;

@Configuration(proxyBeanMethods = false)
class ListingEmailService {
    private static final Logger LOG = Logger.getLogger(ListingEmailService.class.getName());
    private final LambdaClient lambda;
    private final ObjectMapper mapper;
    private final String functionName;
    private final boolean enabled;

    ListingEmailService(LambdaClient lambda, ObjectMapper mapper,
            @Value("${EMAIL_LAMBDA_FUNCTION_NAME:}") String functionName,
            @Value("${EMAIL_ENABLED:true}") boolean enabled) {
        this.lambda = lambda;
        this.mapper = mapper;
        this.functionName = functionName;
        this.enabled = enabled;
    }

    @Bean
    static LambdaClient emailLambdaClient() {
        return LambdaClient.builder().overrideConfiguration(ClientOverrideConfiguration.builder()
                .apiCallTimeout(Duration.ofSeconds(5)).apiCallAttemptTimeout(Duration.ofSeconds(3)).build()).build();
    }

    @TransactionalEventListener
    public void published(ListingPublishedEmail event) {
        if (!enabled) return;
        if (functionName.isBlank()) {
            LOG.warning("Listing email skipped: EMAIL_LAMBDA_FUNCTION_NAME is not configured");
            return;
        }
        try {
            var payload = Map.of("type", "listing-published", "deliveryId", event.deliveryId().toString(),
                    "recipient", event.recipient(), "listingId", event.listingId().toString(), "listingTitle", event.title());
            var response = lambda.invoke(InvokeRequest.builder().functionName(functionName).invocationType(InvocationType.EVENT)
                    .payload(SdkBytes.fromUtf8String(mapper.writeValueAsString(payload))).build());
            if (response.statusCode() != 202) throw new IllegalStateException("Email invocation was not accepted");
        } catch (Exception failure) {
            LOG.severe("Email invocation failed for listing " + event.listingId() + " (" + failure.getClass().getSimpleName() + ")");
        }
    }
}
