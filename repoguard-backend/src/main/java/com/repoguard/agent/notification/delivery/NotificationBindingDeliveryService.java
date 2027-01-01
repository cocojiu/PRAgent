package com.repoguard.agent.notification.delivery;

import com.repoguard.agent.review.execution.ReviewAttemptStageDurations;

import com.repoguard.agent.entity.NotificationChannelBinding;
import com.repoguard.agent.entity.NotificationEvent;
import com.repoguard.agent.mapper.NotificationDeliveryLogMapper;
import com.repoguard.agent.notification.channel.NotificationChannelAdapterRegistry;
import com.repoguard.agent.notification.NotificationMessage;
import com.repoguard.agent.notification.binding.NotificationBindingMatcher;
import com.repoguard.agent.notification.query.NotificationSuccessfulDeliveryQuery;
import java.util.Optional;
import org.springframework.stereotype.Component;

@Component
public class NotificationBindingDeliveryService {

    private final NotificationDeliveryLogMapper deliveryLogMapper;
    private final NotificationChannelAdapterRegistry adapterRegistry;
    private final NotificationDeliveryLogFactory deliveryLogFactory;
    private final NotificationBindingMatcher bindingMatcher;
    private final NotificationSuccessfulDeliveryQuery successfulDeliveryQuery;

    public NotificationBindingDeliveryService(
        NotificationDeliveryLogMapper deliveryLogMapper,
        NotificationChannelAdapterRegistry adapterRegistry,
        NotificationDeliveryLogFactory deliveryLogFactory,
        NotificationBindingMatcher bindingMatcher,
        NotificationSuccessfulDeliveryQuery successfulDeliveryQuery
    ) {
        this.deliveryLogMapper = deliveryLogMapper;
        this.adapterRegistry = adapterRegistry;
        this.deliveryLogFactory = deliveryLogFactory;
        this.bindingMatcher = bindingMatcher;
        this.successfulDeliveryQuery = successfulDeliveryQuery;
    }

    public Optional<NotificationSendResult> deliver(
        NotificationEvent event,
        NotificationMessage message,
        NotificationChannelBinding binding
    ) {
        if (!bindingMatcher.supports(binding, event.getEventType())
            || successfulDeliveryQuery.exists(event.getId(), binding.getId())) {
            return Optional.empty();
        }
        String key = message == null || !java.util.Objects.equals(event.getTaskId(), message.taskId()) ? null
            : ReviewAttemptStageDurations.identity(event.getTaskId(), message.organization(), message.repository());
        long start = System.nanoTime();
        NotificationSendResult result = null;
        try {
            result = adapterRegistry.get(binding.getProvider()).send(message, binding);
        } finally {
            ReviewAttemptStageDurations.emit(key, "notification", (System.nanoTime() - start) / 1_000_000,
                result != null && result.success(), event.getRetryCount() != null && event.getRetryCount() > 0);
        }
        deliveryLogMapper.insert(deliveryLogFactory.create(event, binding, result));
        return Optional.of(result);
    }
}
