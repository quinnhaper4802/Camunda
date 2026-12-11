package com.example.orders.giftcards;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface GiftCardRepository extends JpaRepository<GiftCardEntity, String> {

  /** Locks the card row, so two orders paying at the same time can't spend the same balance. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select g from GiftCardEntity g where g.code = :code")
  Optional<GiftCardEntity> findForUpdate(@Param("code") String code);

  List<GiftCardEntity> findAllByOrderByCreatedAtDesc();

  /** One row: [number of cards this address received, what is left on them]. */
  @Query("select count(g), coalesce(sum(g.balance), 0) from GiftCardEntity g where lower(g.recipientEmail) = :email")
  List<Object[]> receivedBy(@Param("email") String email);
}
