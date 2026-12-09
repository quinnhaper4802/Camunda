package com.example.orders.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.process.TaskInbox;
import com.example.orders.process.TaskInbox.Inbox;
import com.example.orders.process.TaskInbox.Subject;
import com.example.orders.process.TaskInbox.TaskView;
import com.example.orders.process.TaskInbox.View;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

/** Task inbox: validation and status codes. */
@WebMvcTest(TaskController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
class TaskApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private TaskInbox inbox;

  private static final TaskView TASK = new TaskView(42L, "Approve order", "order-process", "UserTask_ApproveOrder", 7L,
      "Anna", List.of("approvers"), 50, Instant.parse("2026-12-10T10:00:00Z"), Instant.parse("2026-12-09T10:00:00Z"),
      false, new Subject("ORDER", "ORD-1"));

  @Test
  void listsTasksForAViewAndPerson() throws Exception {
    when(inbox.list(eq(View.MINE), eq("Anna"), isNull(), eq(50))).thenReturn(new Inbox(List.of(TASK), 3, 1, 0));
    mvc.perform(get("/tasks?view=MINE&me=Anna").with(httpBasic("api", "api-secret")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.tasks[0].subject.id").value("ORD-1"))
        .andExpect(jsonPath("$.open").value(3));
    mvc.perform(get("/tasks?view=EVERYTHING").with(httpBasic("api", "api-secret"))).andExpect(status().isBadRequest());
    mvc.perform(get("/tasks?limit=201").with(httpBasic("api", "api-secret"))).andExpect(status().isBadRequest());
    mvc.perform(get("/tasks?group=a;b").with(httpBasic("api", "api-secret"))).andExpect(status().isBadRequest());
  }

  @Test
  void claimingNeedsANameAndTakingOverNeedsOverride() throws Exception {
    when(inbox.assign(42L, "Anna", false)).thenReturn(TASK);
    mvc.perform(post("/tasks/42/assignment").with(httpBasic("api", "api-secret"))
            .contentType(MediaType.APPLICATION_JSON).content("{\"assignee\": \" Anna \"}"))
        .andExpect(status().isOk()).andExpect(jsonPath("$.assignee").value("Anna"));
    mvc.perform(post("/tasks/42/assignment").with(httpBasic("api", "api-secret"))
            .contentType(MediaType.APPLICATION_JSON).content("{\"assignee\": \"\"}"))
        .andExpect(status().isBadRequest());
    mvc.perform(post("/tasks/42/assignment").with(httpBasic("api", "api-secret"))
            .contentType(MediaType.APPLICATION_JSON).content("{\"assignee\": \"<script>\"}"))
        .andExpect(status().isBadRequest());

    when(inbox.assign(43L, "Ben", false)).thenThrow(new ResponseStatusException(HttpStatus.CONFLICT, "The task is assigned to Anna."));
    mvc.perform(post("/tasks/43/assignment").with(httpBasic("api", "api-secret"))
            .contentType(MediaType.APPLICATION_JSON).content("{\"assignee\": \"Ben\"}"))
        .andExpect(status().isConflict());
  }

  @Test
  void unassignAndUnknownTasks() throws Exception {
    when(inbox.unassign(42L)).thenReturn(TASK);
    mvc.perform(delete("/tasks/42/assignment").with(httpBasic("api", "api-secret"))).andExpect(status().isOk());
    when(inbox.get(9L)).thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "No user task 9."));
    mvc.perform(get("/tasks/9").with(httpBasic("api", "api-secret"))).andExpect(status().isNotFound());
  }

  @Test
  void updateNeedsAPriorityFrom0To100OrADueDate() throws Exception {
    when(inbox.update(eq(42L), eq(90), isNull(), eq(false))).thenReturn(TASK);
    mvc.perform(patch("/tasks/42").with(httpBasic("api", "api-secret"))
            .contentType(MediaType.APPLICATION_JSON).content("{\"priority\": 90}"))
        .andExpect(status().isOk());
    mvc.perform(patch("/tasks/42").with(httpBasic("api", "api-secret"))
            .contentType(MediaType.APPLICATION_JSON).content("{\"priority\": 101}"))
        .andExpect(status().isBadRequest());
    mvc.perform(patch("/tasks/42").with(httpBasic("api", "api-secret"))
            .contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isBadRequest());
    verify(inbox, never()).update(anyLong(), eq(101), any(), anyBoolean());
  }
}
