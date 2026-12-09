package com.example.orders.api;

import com.example.orders.process.TaskInbox;
import com.example.orders.process.TaskInbox.Inbox;
import com.example.orders.process.TaskInbox.TaskView;
import com.example.orders.process.TaskInbox.View;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.time.Instant;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The task inbox: open user tasks of all the app's processes.
 *
 * <ul>
 *   <li>GET /tasks?view=ALL|UNASSIGNED|MINE|OVERDUE&amp;me=...&amp;group=...</li>
 *   <li>GET /tasks/{key}</li>
 *   <li>POST /tasks/{key}/assignment: claim or assign ({"assignee": "...", "override": false})</li>
 *   <li>DELETE /tasks/{key}/assignment: unassign</li>
 *   <li>PATCH /tasks/{key}: priority (0-100) and due date</li>
 * </ul>
 */
@Validated
@RestController
public class TaskController {

  static final String NAME = "[\\p{L}0-9 ._@-]{1,64}";

  public record AssignRequest(
      @NotBlank @Pattern(regexp = NAME, message = "1-64 letters, digits, spaces or . _ @ -") String assignee,
      Boolean override) {}

  public record UpdateRequest(@Min(0) @Max(100) Integer priority, Instant dueDate, Boolean clearDueDate) {}

  private final TaskInbox inbox;

  public TaskController(TaskInbox inbox) {
    this.inbox = inbox;
  }

  @GetMapping("/tasks")
  public Inbox list(
      @RequestParam(defaultValue = "ALL") @Pattern(regexp = "ALL|UNASSIGNED|MINE|OVERDUE",
          message = "must be ALL, UNASSIGNED, MINE or OVERDUE") String view,
      @RequestParam(required = false) @Pattern(regexp = NAME, message = "1-64 letters, digits, spaces or . _ @ -") String me,
      @RequestParam(required = false) @Pattern(regexp = "[A-Za-z0-9_-]{1,40}", message = "a group name") String group,
      @RequestParam(defaultValue = "50") @Min(1) @Max(TaskInbox.MAX_TASKS) int limit) {
    return inbox.list(View.valueOf(view), me == null ? null : me.trim(), group, limit);
  }

  @GetMapping("/tasks/{userTaskKey}")
  public TaskView get(@PathVariable long userTaskKey) {
    return inbox.get(userTaskKey);
  }

  @PostMapping("/tasks/{userTaskKey}/assignment")
  public TaskView assign(@PathVariable long userTaskKey, @Valid @RequestBody AssignRequest request) {
    return inbox.assign(userTaskKey, request.assignee().trim(), Boolean.TRUE.equals(request.override()));
  }

  @DeleteMapping("/tasks/{userTaskKey}/assignment")
  public TaskView unassign(@PathVariable long userTaskKey) {
    return inbox.unassign(userTaskKey);
  }

  @PatchMapping("/tasks/{userTaskKey}")
  public TaskView update(@PathVariable long userTaskKey, @Valid @RequestBody UpdateRequest request) {
    if (request.priority() == null && request.dueDate() == null && !Boolean.TRUE.equals(request.clearDueDate())) {
      throw new org.springframework.web.server.ResponseStatusException(
          org.springframework.http.HttpStatus.BAD_REQUEST, "Give a priority, a due date or clearDueDate.");
    }
    return inbox.update(userTaskKey, request.priority(), request.dueDate(), Boolean.TRUE.equals(request.clearDueDate()));
  }
}
