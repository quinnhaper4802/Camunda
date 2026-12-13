package com.example.orders.notifications;

import io.camunda.client.api.response.ActivatedJob;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The messages the app sends to customers. Camunda hands a job to a worker at least once: when the
 * worker takes longer than the job's timeout, or completing the job fails, the job comes again. The
 * outbox uses the job key as the deduplication id, so the customer gets each message once and a
 * repeated job is only counted.
 */
@Service
public class Outbox {

  private static final Logger LOG = LoggerFactory.getLogger(Outbox.class);
  public static final Set<String> SUBJECTS = Set.of("ORDER", "RETURN", "SUBSCRIPTION", "CASE", "WAITLIST", "FEEDBACK", "SCHEDULE", "DIGEST");

  private final NotificationRepository repository;

  public Outbox(NotificationRepository repository) {
    this.repository = repository;
  }

  public record Message(String notificationId, long jobKey, String subjectType, String subjectId, String recipient,
      String template, String text, String jobType, Long processInstanceKey, String elementId, Instant sentAt,
      int duplicates, Instant lastDuplicateAt) {

    static Message of(NotificationEntity n) {
      return new Message(n.getNotificationId(), n.getJobKey(), n.getSubjectType(), n.getSubjectId(), n.getRecipient(),
          n.getTemplate(), n.getText(), n.getJobType(), n.getProcessInstanceKey(), n.getElementId(), n.getSentAt(),
          n.getDuplicates(), n.getLastDuplicateAt());
    }
  }

  public record TemplateCount(String subjectType, String template, long sent, long duplicates) {}

  public record Overview(List<TemplateCount> templates, long sent, long duplicates, List<Message> latest) {}

  /**
   * Sends the message of this job, unless the job already sent it. Returns true when it was sent now.
   * Runs in its own transaction.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean send(ActivatedJob job, String subjectType, String subjectId, String recipient, String template,
      String text) {
    return send(job.getKey(), job.getType(), job.getProcessInstanceKey(), job.getElementId(), subjectType, subjectId,
        recipient, template, text);
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean send(long jobKey, String jobType, Long processInstanceKey, String elementId, String subjectType,
      String subjectId, String recipient, String template, String text) {
    var existing = repository.findByJobKey(jobKey);
    if (existing.isPresent()) {
      existing.get().countDuplicate();
      LOG.info("[outbox] job {} came again: {} to {} was already sent, not sending it twice", jobKey, template, recipient);
      return false;
    }
    // If two deliveries of the job race, the unique job key fails the second one here: its job fails,
    // Camunda hands it out again, and then the message is found above
    repository.saveAndFlush(new NotificationEntity("MSG-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(),
        jobKey, subjectType, subjectId, recipient, template, text, jobType, processInstanceKey, elementId));
    // In a real app: hand the message to the e-mail service here, with the job key as idempotency key
    LOG.info("[outbox] to={} template={} text=\"{}\"", recipient, template, text);
    return true;
  }

  @Transactional(readOnly = true)
  public List<Message> of(String subjectType, String subjectId) {
    return repository.findBySubjectTypeAndSubjectIdOrderBySentAtAsc(subjectType, subjectId).stream().map(Message::of).toList();
  }

  @Transactional(readOnly = true)
  public Overview overview(String subjectType, String template, int limit) {
    PageRequest page = PageRequest.of(0, limit);
    List<NotificationEntity> latest = subjectType != null && template != null
        ? repository.findBySubjectTypeAndTemplateOrderBySentAtDesc(subjectType, template, page)
        : subjectType != null ? repository.findBySubjectTypeOrderBySentAtDesc(subjectType, page)
        : template != null ? repository.findByTemplateOrderBySentAtDesc(template, page)
        : repository.findAllByOrderBySentAtDesc(page);
    List<TemplateCount> templates = repository.countByTemplate().stream()
        .map(r -> new TemplateCount((String) r[0], (String) r[1], ((Number) r[2]).longValue(),
            r[3] == null ? 0 : ((Number) r[3]).longValue()))
        .sorted(Comparator.comparing(TemplateCount::subjectType).thenComparing(Comparator.comparingLong(TemplateCount::sent).reversed()))
        .toList();
    return new Overview(templates, templates.stream().mapToLong(TemplateCount::sent).sum(),
        templates.stream().mapToLong(TemplateCount::duplicates).sum(), latest.stream().map(Message::of).toList());
  }
}
