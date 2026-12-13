package com.example.orders.webhooks;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface WebhookEndpointRepository extends JpaRepository<WebhookEndpointEntity, String> {

  List<WebhookEndpointEntity> findByActiveTrueOrderByCreatedAtAsc();

  List<WebhookEndpointEntity> findAllByOrderByCreatedAtDesc();
}
