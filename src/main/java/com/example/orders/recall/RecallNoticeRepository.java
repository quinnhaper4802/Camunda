package com.example.orders.recall;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RecallNoticeRepository extends JpaRepository<RecallNoticeEntity, String> {

  List<RecallNoticeEntity> findByRecallIdOrderBySentAtAsc(String recallId);
}
