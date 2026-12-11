package com.example.orders.subscriptions;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SubscriptionRepository extends JpaRepository<SubscriptionEntity, String> {

  List<SubscriptionEntity> findAllByOrderByCreatedAtDesc();

  /** Reads a subscription and locks its row: the API and the workers both write to it. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select s from SubscriptionEntity s where s.subscriptionId = :id")
  Optional<SubscriptionEntity> findForUpdate(@Param("id") String id);

  @org.springframework.data.jpa.repository.Query("select s from SubscriptionEntity s where lower(s.customerEmail) = :email order by s.createdAt desc")
  java.util.List<SubscriptionEntity> ofCustomer(@org.springframework.data.repository.query.Param("email") String email);
}
