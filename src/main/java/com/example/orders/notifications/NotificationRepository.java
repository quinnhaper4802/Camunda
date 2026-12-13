package com.example.orders.notifications;

import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface NotificationRepository extends JpaRepository<NotificationEntity, String> {

  Optional<NotificationEntity> findByJobKey(long jobKey);

  /** For the outgoing webhooks: the messages sent since a moment, oldest first. */
  List<NotificationEntity> findBySentAtGreaterThanEqualOrderBySentAtAsc(java.time.Instant since, Pageable pageable);

  List<NotificationEntity> findBySubjectTypeAndSubjectIdOrderBySentAtAsc(String subjectType, String subjectId);

  List<NotificationEntity> findAllByOrderBySentAtDesc(Pageable pageable);

  List<NotificationEntity> findBySubjectTypeOrderBySentAtDesc(String subjectType, Pageable pageable);

  List<NotificationEntity> findByTemplateOrderBySentAtDesc(String template, Pageable pageable);

  List<NotificationEntity> findBySubjectTypeAndTemplateOrderBySentAtDesc(String subjectType, String template, Pageable pageable);

  @Query("select n.subjectType, n.template, count(n), sum(n.duplicates) from NotificationEntity n group by n.subjectType, n.template")
  List<Object[]> countByTemplate();

  @org.springframework.data.jpa.repository.Query("select n from NotificationEntity n where lower(n.recipient) = :email order by n.sentAt desc")
  List<NotificationEntity> sentTo(@org.springframework.data.repository.query.Param("email") String email, Pageable pageable);
}
