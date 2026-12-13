package com.example.orders.webhooks;

import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface WebhookDeliveryRepository extends JpaRepository<WebhookDeliveryEntity, String> {

  boolean existsByEndpointIdAndNotificationId(String endpointId, String notificationId);

  List<WebhookDeliveryEntity> findAllByOrderByCreatedAtDesc(Pageable page);

  List<WebhookDeliveryEntity> findByEndpointIdOrderByCreatedAtDesc(String endpointId, Pageable page);

  @Query("select d.endpointId, d.status, count(d) from WebhookDeliveryEntity d group by d.endpointId, d.status")
  List<Object[]> countByEndpointAndStatus();
}
