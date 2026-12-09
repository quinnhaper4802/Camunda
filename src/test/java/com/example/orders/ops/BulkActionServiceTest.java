package com.example.orders.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderRepository;
import com.example.orders.process.BatchOperations;
import com.example.orders.process.BatchOperations.Instance;
import com.example.orders.process.BatchOperations.Item;
import com.example.orders.process.BatchOperations.Status;
import io.camunda.client.api.search.response.ProcessDefinition;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Which instances a bulk action picks, and how they're grouped into batches. */
class BulkActionServiceTest {

  private final BatchOperations batches = mock(BatchOperations.class);
  private final BulkActionRepository repository = mock(BulkActionRepository.class);
  private final OrderRepository orders = mock(OrderRepository.class);
  private final RepairRepository log = mock(RepairRepository.class);
  private final BulkActionService service = new BulkActionService(batches, repository, orders, log);

  @BeforeEach
  void setUp() {
    when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
    when(batches.status(any())).thenReturn(new Status(null, null, null, null, 0, List.of()));
    ProcessDefinition order = definition(100L, 22);
    ProcessDefinition shipping = definition(200L, 11);
    when(batches.latest("order-process")).thenReturn(order);
    when(batches.latest("shipping-process")).thenReturn(shipping);
  }

  private static ProcessDefinition definition(long key, int version) {
    ProcessDefinition d = mock(ProcessDefinition.class);
    when(d.getProcessDefinitionKey()).thenReturn(key);
    when(d.getVersion()).thenReturn(version);
    return d;
  }

  private void order(String id, long key, Instance... family) {
    OrderEntity o = mock(OrderEntity.class);
    when(o.getProcessInstanceKey()).thenReturn(key);
    when(orders.findById(id)).thenReturn(Optional.of(o));
    when(batches.family(key)).thenReturn(List.of(family));
  }

  @Test
  void retryResolvesOnlyInstancesThatOwnAnIncidentAndClearsTheOutageFirst() {
    order("ORD-1", 1L, new Instance(1L, "order-process", 100L, 22, false),
        new Instance(11L, "shipping-process", 200L, 11, true));
    order("ORD-2", 2L, new Instance(2L, "order-process", 100L, 22, false));
    when(batches.resolveIncidents(List.of(11L))).thenReturn("B1");

    var result = service.run(BulkActionService.RETRY_INCIDENTS, List.of("ORD-1", "ORD-2", "ORD-X", "ORD-1"), "anna");

    verify(batches).clearSimulatedOutage(11L);
    verify(batches).resolveIncidents(List.of(11L));
    assertThat(result.batches()).hasSize(1);
    assertThat(result.batches().get(0).items()).extracting(i -> i.orderId()).containsExactly("ORD-1");
    assertThat(result.skipped()).extracting(s -> s.orderId() + ": " + s.reason())
        .containsExactly("ORD-2: No open incident.", "ORD-X: Unknown order.");
  }

  @Test
  void moveMakesOneBatchPerSourceVersion() {
    order("ORD-1", 1L, new Instance(1L, "order-process", 21L, 21, false),
        new Instance(11L, "shipping-process", 210L, 10, false));
    order("ORD-2", 2L, new Instance(2L, "order-process", 21L, 21, false));
    order("ORD-3", 3L, new Instance(3L, "order-process", 100L, 22, false));
    when(batches.mapping(21L, 100L)).thenReturn(List.of("Task_A", "Task_B"));
    when(batches.mapping(210L, 200L)).thenReturn(List.of("Task_ShipOrder"));
    when(batches.migrate(List.of(1L, 2L), 100L, List.of("Task_A", "Task_B"))).thenReturn("B1");
    when(batches.migrate(List.of(11L), 200L, List.of("Task_ShipOrder"))).thenReturn("B2");

    var result = service.run(BulkActionService.MOVE_TO_LATEST, List.of("ORD-1", "ORD-2", "ORD-3"), "anna");

    assertThat(result.batches()).extracting(b -> b.batchOperationKey()).containsExactly("B1", "B2");
    assertThat(result.batches().get(0).label()).isEqualTo("order-process v21 → v22: 2 instances of 2 orders");
    assertThat(result.skipped()).extracting(s -> s.reason()).containsExactly("Already on the newest version.");
  }

  @Test
  void versionsWithNothingInCommonAreSkippedNotSent() {
    order("ORD-1", 1L, new Instance(1L, "order-process", 1L, 1, false));
    when(batches.mapping(1L, 100L)).thenReturn(List.of());
    var result = service.run(BulkActionService.MOVE_TO_LATEST, List.of("ORD-1"), "anna");
    assertThat(result.batches()).isEmpty();
    assertThat(result.skipped().get(0).reason()).contains("share no element");
    verify(batches, never()).migrate(anyList(), anyLong(), anyList());
  }

  @Test
  void finishedOrStoppedOrdersAreSkipped() {
    order("ORD-1", 1L); // root no longer running: empty family
    var result = service.run(BulkActionService.RETRY_INCIDENTS, List.of("ORD-1"), "anna");
    assertThat(result.skipped().get(0).reason()).contains("isn't running");
    verify(batches, never()).resolveIncidents(anyList());
  }

  @Test
  void afterTheBatchAnInstanceWithoutAnItemWasSkipped() {
    var entity = new BulkActionEntity("B9", BulkActionService.RETRY_INCIDENTS, "x",
        List.of(new BulkActionEntity.Target(1L, "ORD-1", "order-process"),
            new BulkActionEntity.Target(11L, "ORD-1", "shipping-process")), "anna");
    when(repository.findById("B9")).thenReturn(Optional.of(entity));
    when(batches.status(eq("B9"))).thenReturn(new Status("COMPLETED", "RESOLVE_INCIDENT", null,
        java.time.Instant.now().minusSeconds(60), 1,
        List.of(new Item(11L, "COMPLETED", null, null))));
    var view = service.get("B9");
    assertThat(view.items()).extracting(i -> i.state()).containsExactly("SKIPPED", "COMPLETED");
    assertThat(view.completed()).isEqualTo(1);
    assertThat(view.state()).isEqualTo("COMPLETED");
  }

  @Test
  void aFinishedBatchWhoseItemsHaventReachedTheSearchIsStillRunning() {
    var entity = new BulkActionEntity("B8", BulkActionService.MOVE_TO_LATEST, "x",
        List.of(new BulkActionEntity.Target(1L, "ORD-1", "order-process")), "anna");
    when(repository.findById("B8")).thenReturn(Optional.of(entity));
    // Finished a moment ago, but the item (and even the counters) aren't in the search yet
    when(batches.status(eq("B8"))).thenReturn(new Status("COMPLETED", "MIGRATE_PROCESS_INSTANCE", null,
        java.time.Instant.now(), 0, List.of()));
    var view = service.get("B8");
    assertThat(view.state()).isEqualTo("ACTIVE");
    assertThat(view.items()).extracting(i -> i.state()).containsExactly("PENDING");
  }
}
