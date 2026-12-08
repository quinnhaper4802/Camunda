package com.example.orders.giftcards;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface GiftCardEntryRepository extends JpaRepository<GiftCardEntryEntity, Long> {

  Optional<GiftCardEntryEntity> findByOrderIdAndKind(String orderId, String kind);

  List<GiftCardEntryEntity> findByCodeOrderByIdAsc(String code);
}
