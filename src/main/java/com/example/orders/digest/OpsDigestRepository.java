package com.example.orders.digest;

import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface OpsDigestRepository extends JpaRepository<OpsDigestEntity, String> {

  Optional<OpsDigestEntity> findByProcessInstanceKey(Long processInstanceKey);

  List<OpsDigestEntity> findAllByOrderByPeriodToDesc(Pageable page);
}
