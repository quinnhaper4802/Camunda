package com.example.orders.suppliers;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface QuoteRepository extends JpaRepository<QuoteEntity, Long> {

  Optional<QuoteEntity> findByRfqIdAndSupplier(String rfqId, String supplier);

  List<QuoteEntity> findByRfqIdOrderByIdAsc(String rfqId);

  @org.springframework.data.jpa.repository.Query("select q from QuoteEntity q where exists "
      + "(select 1 from RfqEntity r where r.rfqId = q.rfqId and r.createdAt > :from) order by q.id")
  List<QuoteEntity> ofRequestsAfter(@org.springframework.data.repository.query.Param("from") java.time.Instant from);

  List<QuoteEntity> findByRfqIdIn(Collection<String> rfqIds);
}
