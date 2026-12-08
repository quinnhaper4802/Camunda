# Camunda 8 order demo (Spring Boot)

A complete, runnable Camunda 8.8 sample: an order fulfillment process with job workers, a DMN decision, a user task with a form, a BPMN error, a message, a timer, retries/incidents and automated process tests.

```
(Order received) → [Check stock] → <In stock?> ─no→ [Notify: out of stock] → (Cancelled)
                                        │yes
                                        ▼
                     [Decide if approval is needed]  ← DMN table
                                        │
                              <Needs approval?> ─yes→ [Approve order] (user task) → <Approved?> ─no→ [Notify: rejected] → (Rejected)
                                        │no                                              │yes
                                        ▼                                                ▼
                                  [Charge card] ──(Card declined error)──→ [Notify: payment failed] → (Cancelled)
                                        │
                                  [Ship order]  (retries, incident on outage)
                                        │
                       [Wait for delivery confirmation]  ← message "DeliveryConfirmed"
                          │                  └──(10 min timer)──→ [Notify: delayed] → (Escalated)
                          ▼
                  [Notify: completed] → (Order completed)
```

## What each Camunda feature looks like in code

| Feature | Where |
|---|---|
| BPMN process (service, business rule, user, receive tasks, gateways, boundary events) | `src/main/resources/camunda/order-process.bpmn` |
| DMN decision table (hit policy FIRST) | `src/main/resources/camunda/order-approval.dmn` |
| User task form (shown in Tasklist) | `src/main/resources/camunda/approve-order.form` |
| Auto-deploy on startup (`@Deployment`) | `OrderApplication.java` |
| Worker with typed variables (`@VariablesAsType`) | `workers/InventoryWorker.java` |
| Worker with single variables + **BPMN error** (`CamundaError.bpmnError`) | `workers/PaymentWorker.java` |
| Manual complete/fail with **retries and backoff** (`autoComplete = false`) | `workers/ShippingWorker.java` |
| One worker for many tasks via **task headers** (`@CustomHeaders`) | `workers/NotificationWorker.java` |
| Start instances + **publish messages** with `CamundaClient` | `api/OrderController.java` |
| Process tests (user task, message, timer, error) | `src/test/java/.../OrderProcessTest.java` |

## Prerequisites

- **Java 21** (JDK), for example: `winget install EclipseAdoptium.Temurin.21.JDK`
- **Maven 3.9+** (or open the project in IntelliJ IDEA, which bundles Maven)
- **Camunda 8 Run 8.8** (local Camunda: engine, Operate, Tasklist). Download it from the Camunda website (Self-Managed → Camunda 8 Run) and unzip it.
- Optional: **Camunda Desktop Modeler** to view and edit the `.bpmn`, `.dmn` and `.form` files
- Only for `mvn test`: **Docker Desktop** (the tests start Camunda in a container)

## Run it

1. Start Camunda 8 Run. From this project folder:

   ```powershell
   .\scripts\camunda.ps1 start     # also: status, stop
   ```

   The helper expects Camunda 8 Run in `%USERPROFILE%\tools\camunda8-run-8.8.49\c8run-8.8.49`. Pass `-C8RunDir <folder>` or set `C8RUN_HOME` if yours is elsewhere. You can also run `.\c8run.exe start` inside the Camunda 8 Run folder itself.

   - Operate: http://localhost:8080/operate (login `demo` / `demo`)
   - Tasklist: http://localhost:8080/tasklist
   - REST API: http://localhost:8080/v2, gRPC: localhost:26500

2. Start this app (in this folder). It deploys the process, decision and form, then starts the workers on port **8081**:

   ```powershell
   mvn spring-boot:run
   ```

3. Place an order:

   ```powershell
   $body = @{ customerEmail = "anna@example.com"; amount = 250; items = @(@{ sku = "SKU-1"; quantity = 2 }) } | ConvertTo-Json
   $order = Invoke-RestMethod -Method Post -Uri http://localhost:8081/orders -ContentType "application/json" -Body $body
   $order
   ```

   The instance runs through stock check, decision, payment and shipping, then waits for the delivery message. Watch it in Operate.

4. Confirm delivery (within 10 minutes, otherwise the timer escalates):

   ```powershell
   Invoke-RestMethod -Method Post -Uri "http://localhost:8081/orders/$($order.orderId)/delivery-confirmed"
   ```

## Try the other paths

Fastest: send one order per scenario with the script (add `-ConfirmDelivery` to also finish the happy path):

```powershell
.\scripts\run-scenarios.ps1 -ConfirmDelivery
```

Or change the request body of step 3 yourself:

| Scenario | Body changes | What happens |
|---|---|---|
| Out of stock | `items = @(@{ sku = "OOS-1"; quantity = 1 })` | Ends at "Order cancelled (no stock)" |
| Manager approval | `amount = 5000` | A task waits in **Tasklist**: claim it, tick "Approve", complete |
| VIP skips approval | `amount = 5000; customerTier = "VIP"` | DMN returns `needsApproval = false` |
| Card declined | `paymentMethod = "DECLINED-CARD"` | BPMN error → "payment failed" path (no incident) |
| Technical failure | `simulateShippingOutage = $true` | 3 failed attempts, 5 s apart → **incident in Operate**. Fix: set the variable to `false` in Operate, then Retry |
| Delivery timeout | Don't call step 4 | After 10 minutes → "Delivery escalated" |

The same calls with curl:

```bash
curl -X POST http://localhost:8081/orders -H "Content-Type: application/json" \
  -d '{"customerEmail":"anna@example.com","amount":250,"items":[{"sku":"SKU-1","quantity":2}]}'

curl -X POST http://localhost:8081/orders/ORD-XXXXXXXX/delivery-confirmed
```

## Run the tests

Docker Desktop must be running:

```powershell
mvn test
```

The tests cover the happy path, out of stock, approval rejected, VIP, declined card and the delivery timer (the test moves the engine clock forward instead of waiting).

## Configuration

`src/main/resources/application.yaml` points to Camunda 8 Run (`http://localhost:8080` REST, `http://localhost:26500` gRPC, no auth). For other setups:

- **Docker Compose distribution**: REST is usually on `http://localhost:8088`.
- **API auth turned on** (basic): set `camunda.client.auth.method: basic` with username and password.
- **Camunda SaaS**: set `camunda.client.mode: saas` and the client credentials from the Console (`camunda.client.auth.client-id`, `client-secret`, and `camunda.client.cloud.cluster-id`, `region`).

## Good practices this sample follows

- **Business errors are BPMN errors** (modeled and visible in the diagram); **technical errors are retried** and become incidents.
- **Workers are idempotent-minded**: a job can run more than once (timeouts, retries), so real payment and shipping calls should use an idempotency key such as `orderId`.
- **Workers return only what they changed** (small variable payloads).
- **Correlation by business key** (`orderId`), and the message TTL covers the case where the message arrives before the instance waits.
