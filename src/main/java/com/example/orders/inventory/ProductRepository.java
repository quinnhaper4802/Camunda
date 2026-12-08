package com.example.orders.inventory;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ProductRepository extends JpaRepository<ProductEntity, String> {

  /**
   * Reads a product and locks its row until the transaction ends (SELECT ... FOR UPDATE).
   * The reserve-stock jobs of one order run in parallel, and many orders run at once: the lock
   * makes "check stock, then take it" atomic, so stock can never be oversold.
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select p from ProductEntity p where p.sku = :sku")
  Optional<ProductEntity> findForUpdate(@Param("sku") String sku);

  List<ProductEntity> findAllByOrderBySkuAsc();
}
