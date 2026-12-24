# Camunda 8 order demo (Spring Boot)

A complete, runnable Camunda 8.8 sample: an order fulfillment process with job workers, DMN, a user task with a form, connectors (REST, inbound webhook, AI agent), multi-instance, a call activity, an event subprocess, compensation, escalation, an order database, real inventory with automatic restocking, supplier quotes collected in parallel (a multi-instance subprocess that stops at enough answers or a deadline), back-orders that wait for the restock (process-to-process messages, a deadline), customer returns with a warehouse inspection, promotions and promo codes, gift cards that pay part of an order (a saga with compensation), product recalls with a signal broadcast, subscriptions that place an order every N days (a long-running timer loop), a stock report that starts by itself every 5 minutes (a timer start event), support cases where an agent picks the steps (an ad-hoc sub-process), a secured REST API, a web dashboard, Docker Compose and automated tests.

```
(Order received: API or webhook) → [Register order] → [Find automatic promotions] (DMN, COLLECT)
  → [Price order] (discounts + promo code) → [Reserve stock] ×N (multi-instance, one per item)
       └ compensation: [Release promo code]    └ compensation: [Release reserved stock]
  → [Check reservations] → <In stock?> ─no→ <Can wait for restock?> ─no→ (undo: stock, promo code) → [Notify: out of stock] → (Cancelled: no stock)
                               │                     │yes
                               │        [Place back-order] (restock what is missing) → [Notify: back-ordered] → <event-based gateway>
                               │            ├─(message "StockArrived", key = orderId)→ [Resume back-order] → back to [Reserve stock]
                               │            └─(deadline timer, =backorderUntil)→ give up: undo → [Notify: out of stock] → (Cancelled: no stock)
                               │yes
                     [Fraud checks] (sub-process; inclusive gateway runs only the checks that apply:
                               │      e-mail if standard customer, velocity from 500 EUR, gift card if one is used;
                               │      blocklisted address → terminate end event stops the other checks)
                      <Blocked?> ─yes (blocklisted, or 2 red flags)→ (undo: stock, promo code) → [Notify: order blocked] → (Rejected)
                               │no
                     [Decide if approval is needed]  ← DMN (1 red flag → approval, even for VIPs)
                               │
                      <Needs approval?> ─yes→ [AI risk review] (AI agent connector, Claude)
                               │no                 └─(AI unavailable)→ [Mark AI review unavailable]
                               │                   ▼
                               │            [Approve order] (user task for "approvers", due date, shows the AI review) ─rejected→ (undo) → (Rejected)
                               │                   │  ×2 in a row from 10,000 EUR (four-eyes rule; a task listener refuses the same person twice)
                               │                   ├─(every 2 min, max 3, non-interrupting)→ [Remind approvers]
                               │                   ├─(after 5 min, non-interrupting)→ [Hand over to managers] (candidate group "managers", priority 90)
                               ▼                   │approved
                         [Pay with gift card] (takes what it can; nothing without a gift card)
                               │   └ compensation: [Give gift card balance back]
                      <Rest to pay by card?> ─no (gift card paid all)──────────────────┐
                               │yes                                                    │
                         [Charge card (the rest)] ─(card declined)→ (undo: gift card, stock, promo code) → [Notify: payment failed] → (Payment failed)
                               │   └ compensation: [Refund payment]                    │
                               ├←──────────────────────────────────────────────────────┘
                    [Convert amount to USD] (REST connector) ─(rate unavailable)→ continue without it
                               │
                    [Ship and deliver] (call activity → shipping-process)
                               │   └─(DELIVERY_LATE escalation, non-interrupting)→ [Notify: delayed]
                    [Notify: completed] → (Completed)

  Event subprocess "Customer cancels order" (message CancelOrder, interrupting):
    → [Undo completed work] (compensation throw: refunds the card if charged, gives the gift card balance back, releases stock and the promo code) → [Notify: cancelled]

  Event subprocess "Customer changes address" (message AddressChangeRequested, NON-interrupting: any number of times):
    → [Change delivery address] → <Changed?> ─yes→ [Notify: address changed]
                                      └─no (parcel already with the carrier)→ [Notify: too late to change]

  Event subprocess "Product recalled?" (signal ProductRecalled, NON-interrupting: every running order gets it):
    → <Order contains the recalled SKU?> ─no→ (Not affected: the order carries on)
                   │yes
       (Keep recall details) → (throw error ORDER_RECALLED)
  Event subprocess "Stop recalled order" (error ORDER_RECALLED, interrupting):
    → [Undo completed work] (compensation throw) → [Notify: order stopped (recall)]

shipping-process: [Ship order] (uses up the reserved stock; retries, incident on outage) → [Wait for delivery confirmation] (message)
                     └─(10 min timer, non-interrupting)→ (throw DELIVERY_LATE escalation)

restock-process:  (message "LowStock", key = SKU) → [Plan restock] → [Get a quote from each supplier] ×3 (parallel subprocess:
                     [Request quote] → (message "QuoteReceived", key = rfqId:supplier); done at 2 quotes, or at the 15 s deadline)
                     → [Collect quotes] → <Any quote?> ─no→ [Give up for now] → (Not reordered: no quote)
                     → [Decide what matters] (DMN: speed or price) → [Pick the best quote] (FEEL sort)
                     → [Create purchase order] → (delivery timer: the chosen supplier's lead time) → [Add delivered stock]
                     → [Find orders waiting for it] → [Tell waiting orders: stock arrived] ×N (send task, publishes "StockArrived")
                     └─(NOT_REORDERABLE error)→ (Not reordered: discontinued)

return-process:   (return requested) → [Create return label] → [Notify: label] → <event-based gateway>
                     ├─(message "ReturnItemReceived", key = returnId)→ [Inspect returned item] (user task)
                     │      ├─ accepted → [Refund customer] → <resellable?> ─ yes → [Put item back in stock]
                     │      │                                                └ no (damaged) ──────────┐
                     │      │                                             [Notify: refunded] ←───────┘
                     │      └─ rejected → [Notify: rejected]
                     └─(shipping deadline timer, 14 days)→ [Notify: expired]

recall-process:   (recall requested) → [Quarantine shelf stock] → (throw signal "ProductRecalled": stops running orders)
                     → [Find delivered orders] → [Send recall notice, open free return] ×N (parallel multi-instance)
                     → [Close recall]

subscription-process (one long-running instance per subscription, a loop):
  (subscribed) → [Prepare order] → [Place order] (call activity → order-process) → [Record order result, plan next]
                    ▲                → <Continue?> ─ last order placed ─→ [Notify: completed] → (Completed)
                    │                      │       └ 2 failed in a row ─→ [Notify: stopped] → (Stopped)
                    │                      │ yes
                    │               <event-based gateway: wait for the next order>
                    └──────────────── ├─(timer: date from nextDeliveryAt)
                                      ├─(message SubscriptionSkip)→ [Move next order one interval later] → back to waiting
                                      ├─(message SubscriptionPause)→ [Pause] → <wait while paused>
                                      │       ├─(message SubscriptionResume)→ [Resume] → back to waiting
                                      │       └─(message SubscriptionCancel)→ [Notify: cancelled] → (Cancelled)
                                      └─(message SubscriptionCancel)→ [Notify: cancelled] → (Cancelled)

support-case:     (customer complained) → [Tell customer: we're on it]
                     → [Handle the case] (ad-hoc sub-process: no flows inside, the agent activates steps through the API)
                     │    [Refund customer]  [Send replacement]  [Send goodwill gift card]  [Call the customer] (user task)
                     │    [Close case] → caseClosed = true: completion condition met, what still runs is cancelled
                     → [Tell customer: resolved] → (Case closed)

support-case-ai:  (customer complained) → [Tell customer: we're on it]
                     → [Claude handles the case] (AI Agent sub-process: Claude calls the activities inside as tools)
                     │    [Look up the case]  [Refund customer]  [Send replacement]  [Send goodwill gift card]
                     │    [Call the customer] (user task: a person calls, what was agreed goes back to Claude)
                     │    Claude answers without a tool call → the sub-process completes
                     ├→ [Record the resolution] (Claude's answer) → [Tell customer: resolved] → (Case closed)
                     └─(error AI_UNAVAILABLE)→ [Hand the case to a person] (starts support-case) → (Handed to a person)

waitlist-process: (customer joined) → [Notify: on the waitlist] → <event-based gateway: wait for the product>
                     ├─(message ProductBackInStock, key waitlistId)→ [Notify: back in stock] → (Customer told)
                     ├─(message WaitlistLeft)→ [Record: left] → (Left)
                     └─(timer: date from waitUntil)→ [Notify: waitlist ended] → (Waitlist ended)

feedback-process: (message OrderDelivered, key orderId) → (timer: askAfter) → [Ask for feedback]
                     → [Wait for the answer] (receive task, message FeedbackGiven) ──(boundary timer: answerWithin)→ [Record: no answer] → (No answer)
                     → [Decide the follow-up] (DMN feedback-followup) → <Follow-up?>
                          ├─ thank (4-5 ★) → [Notify: thanks] → (Thanked)
                          ├─ apologize (2-3 ★) → [Create an apology code] → [Notify: sorry, with the code] → (Apologized)
                          └─ call back (1 ★, or VIP with 1-2 ★) → [Open a support case] (starts support-case) → [Notify: we will call] → (Support case opened)

scheduled-order:  (order scheduled) → [Notify: order scheduled] → <event-based gateway: wait for the time>
                     ├─(timer: date from placeAt)→ [Place the order] → (Order placed)
                     │        └─(error PLACE_REFUSED, boundary)→ [Notify: could not place] → (Not placed)
                     └─(message ScheduledOrderCancelled, key scheduleId)→ [Notify: schedule cancelled] → (Cancelled)

ops-digest:       (every day at 07:00 UTC | message OpsDigestRequested) → [Collect the figures] → <Needs attention?>
                     ├─ yes → [Send: needs attention] → (On-call told)
                     └─ no (default) → [Send: all quiet] → (Digest sent)

stock-count:      (count started) → [Count the shelf] (user task, parallel multi-instance: one per product) ──(boundary timer: countWithin)→ [Record: expired] → (Count expired)
                     → [Compare with the books] → <Differences?>
                          ├─ none → [Record: stock matches] → (Stock matches)
                          ├─ big ones → [Approve the corrections] (user task, managers) → <Approved?> ─ no → [Record: rejected] → (Corrections rejected)
                          │                                                                    └ yes ─┐
                          └─ small ones (default) ─────────────────────────────────────────→ [Correct the stock] → (Stock corrected)

webhook-delivery: (delivery queued) → [Send the webhook] → <Delivered?>
                     ├─ yes → (Delivered)
                     ├─ no, try again → (timer: retryAfter) → back to [Send the webhook]
                     └─ no, give up (default) → [Record: gave up] → (Gave up)
```

## What each feature looks like in code

| Feature | Where |
|---|---|
| Main process, all BPMN patterns | `src/main/resources/camunda/order-process.bpmn` |
| Child process (call activity, timer, escalation) | `src/main/resources/camunda/shipping-process.bpmn` |
| Supplier quotes: parallel multi-instance subprocess with a completion condition (`numberOfCompletedInstances >= quotesNeeded`), a boundary timer as deadline, one message per instance (correlation key `rfqId:supplier`) | `SubProcess_Quotes`, `Timer_QuoteDeadline` in `restock-process.bpmn`; `workers/QuoteWorker.java`, `suppliers/SupplierPortal.java` |
| DMN decides the rule, FEEL applies it: `supplier-choice` says FASTEST or CHEAPEST, a script task sorts the quotes with `sort(list, function)` | `src/main/resources/camunda/supplier-choice.dmn`, `Task_PickQuote` in `restock-process.bpmn` |
| Approval deadlines: user task candidate group and due date (`zeebe:assignmentDefinition`, `zeebe:taskSchedule` with FEEL), an execution listener, non-interrupting boundary timers (a time cycle `R3/...` and a duration), changing an open user task from a worker (`newUpdateUserTaskCommand`) | `UserTask_ApproveOrder`, `Timer_RemindApprovers`, `Timer_ApprovalOverdue` in `order-process.bpmn`; `workers/ApprovalWorker.java` |
| Fraud checks: inclusive gateway (split runs every branch whose condition is true, join waits for exactly those, default flow when none applies), terminate end event inside an embedded sub-process, sub-process input/output mappings that sum up the results in FEEL | `SubProcess_FraudChecks`, `Gateway_FraudSplit`, `End_Blocklisted` in `order-process.bpmn`; `workers/FraudWorker.java`, `fraud/FraudService.java`; rule `Rule_FraudSignal` in `order-approval.dmn` |
| Four-eyes approval: sequential multi-instance user task (`inputCollection = approvalRounds`, completion condition `approved = false`), a task listener (`completing`) that denies a completion, the assignee as the decider, candidate group and priority as FEEL expressions | `UserTask_ApproveOrder` in `order-process.bpmn`; `ApprovalWorker.fourEyes`, `OrderProcessService.decideApproval` |
| Stock report: a timer start event with a time cycle (`R/PT5M`), a second start event by message without a correlation key, an exclusive gateway with a default flow | `src/main/resources/camunda/stock-report.bpmn`; `workers/StockReportWorker.java`, `stockreport/` |
| Restock process (message start event with correlation key) | `src/main/resources/camunda/restock-process.bpmn`; `workers/RestockWorker.java`, `inventory/RestockTrigger.java` |
| Return process (event-based gateway: message vs. timer, user task, gateway on form data) | `src/main/resources/camunda/return-process.bpmn`, `inspect-return.form`; `workers/ReturnWorker.java` |
| Return rules (only delivered orders, return window, one open return per order) | `returns/ReturnService.java` |
| Signal throw event: one recall reaches every running order (one-to-many, unlike a message) | `Event_BroadcastRecall` in `src/main/resources/camunda/recall-process.bpmn`; `workers/RecallWorker.java` |
| Signal catch in a non-interrupting event subprocess, filtering with a FEEL `some ... satisfies`, then an error end event that triggers an interrupting error event subprocess | `EventSubProcess_ProductRecalled`, `EventSubProcess_StopRecalledOrder` in `order-process.bpmn` |
| Multi-instance over a list a worker returned (one notice per delivered order) | `Task_NotifyDeliveredCustomer` in `recall-process.bpmn` |
| Recall rules (recall once, quarantine, no sales or restocks, free returns outside the window) | `recall/RecallService.java`, `inventory/InventoryService.java` |
| Long-running instance with a timer loop: a timer date from data (`=nextDeliveryAt`), a call activity into order-process every cycle, an event-based gateway that waits for the timer or a customer message | `src/main/resources/camunda/subscription-process.bpmn`; `workers/SubscriptionWorker.java` |
| Messages to a waiting instance (correlation key `subscriptionId`, TTL so a message sent while an order runs waits for the gateway) | `process/SubscriptionProcessService.java`, `api/SubscriptionController.java` |
| Subscription rules (schedule, one pending request at a time, stop after two failed orders) | `subscriptions/SubscriptionService.java` |
| Promotions: DMN with the COLLECT hit policy (all matching rules), FEEL in an input expression | `src/main/resources/camunda/order-promotions.dmn`, `Task_FindPromotions` in the BPMN |
| Pricing and promo codes (best percentage wins, codes used once, compensation gives them back) | `promotions/PromotionService.java`, `workers/PricingWorker.java` |
| Saga: two payment steps (gift card, then card), each with its own compensation handler; a gateway skips the card when the gift card paid all | `Task_RedeemGiftCard`, `Gateway_CardNeeded`, `Task_RestoreGiftCard` in `order-process.bpmn`; `workers/GiftCardWorker.java` |
| Gift card ledger (every balance change is a booking, one per order and kind, so retries change nothing) | `giftcards/GiftCardService.java`, `giftcards/GiftCardEntryEntity.java` |
| Evaluate a DMN decision from your own app (price preview) | `process/PromotionDecision.java` |
| DMN decision table | `src/main/resources/camunda/order-approval.dmn` |
| User task form (shows the AI review) | `src/main/resources/camunda/approve-order.form` |
| Back-orders: an event-based gateway that waits for a message or a deadline (`timeDate` from data), a loop back to an earlier step | `Gateway_CanBackorder`, `Gateway_WaitForStock`, `Event_StockArrived`, `Timer_BackorderDeadline` in `order-process.bpmn`; `workers/BackorderWorker.java` |
| Process-to-process messaging: restock-process wakes every waiting order (multi-instance send task, correlation key `orderId`, TTL) | `Task_FindBackorders`, `Task_WakeBackorders` in `restock-process.bpmn`; `workers/BackorderWorker.java` |
| Multi-instance task + script task (FEEL) | `Task_ReserveStock`, `Task_CheckReservations` in the BPMN; `workers/InventoryWorker.java` |
| Inventory database with row locking (no overselling) and idempotent reservations | `inventory/InventoryService.java`, `inventory/ProductRepository.java` |
| Compensation on a multi-instance task (release stock) + compensation throw events on failure paths | `Task_ReleaseStock`, `Event_Release*` in the BPMN |
| Inbound webhook connector (start event) | `StartEvent_OrderReceived` in the BPMN |
| REST connector calling a public API (frankfurter.dev) | `Task_GetUsdAmount` in the BPMN |
| AI agent connector (Anthropic Claude) | `Task_AiRiskReview` in the BPMN |
| Agentic orchestration: an AI Agent sub-process where Claude picks the activities as tools (`fromAi` parameters, `toolCallResult` per activation, `outputCollection`), a user task as a tool, and a BPMN error that hands the case to a person | `support-case-ai.bpmn`, `workers/SupportAgentWorker.java` |
| Change the delivery address: a non-interrupting message event subprocess that can run many times, a job in it updating the order's root variable, a row lock that orders it against "Ship order" | `EventSubProcess_ChangeAddress` in `order-process.bpmn`; `workers/AddressWorker.java`, `OrderService.changeAddress` |
| Support case: an ad-hoc sub-process whose activities an agent picks through the API (`newActivateAdHocSubProcessActivitiesCommand`), each activation with its own local variables, `activeElementsCollection` for the steps a case starts with, a completion condition with `cancelRemainingInstances` | `AdHoc_HandleCase` in `support-case.bpmn`; `process/SupportProcessService.java`, `workers/SupportWorker.java`, `support/SupportCaseService.java` |
| Back-in-stock waitlist: an event-based gateway (2 messages, 1 timer), one message per waiting instance because a message is correlated to at most one instance of a process, a message TTL and id | `waitlist-process.bpmn`, `process/WaitlistProcessService.java` |
| Customer feedback: a message start event whose correlation key allows one instance per order, a receive task with a boundary timer, a DMN result that picks the way, one process starting another through the app | `feedback-process.bpmn`, `feedback-followup.dmn`, `workers/FeedbackWorker.java` |
| Model check: the app's BPMN and DMN read as XML and checked against its own job workers (found by classpath scanning for `@JobWorker`) | `process/ModelCheck.java` |
| Customer tracking page: a public page whose link is signed with an HMAC of the order id, so it needs no login and no account | `tracking/OrderTracking.java`, `static/track.html` |
| Daily ops digest: a timer start event with a cron expression next to a message start event, and one job type behind two tasks told apart by a task header | `ops-digest.bpmn`, `digest/OpsDigests.java` |
| Stock count: a parallel multi-instance user task (one per product) with local variables from input mappings and an output collection, an interrupting boundary timer on the multi-instance body, a manager's user task only when a gateway says so | `stock-count.bpmn`, `stockcount/StockCounts.java` |
| Outgoing webhooks: retries modelled in BPMN (a gateway on the worker's result, a timer with a duration from a variable for exponential backoff, a loop back) instead of job retries; HMAC-signed bodies | `webhook-delivery.bpmn`, `webhooks/Webhooks.java` |
| Scheduled order: a timer with an absolute date from a variable, an event-based gateway with a cancel message, and a BPMN error caught by an error boundary event | `scheduled-order.bpmn`, `workers/ScheduledOrderWorker.java` |
| User task wait times: typical and 90th percentile time per kind of task and per person, from the user task search | `process/TaskTimes.java` |
| Change history: a Spring MVC interceptor writes every POST, PUT, PATCH and DELETE after the answer | `activity/ActivityLog.java` |
| Customer segments (RFM): recency, frequency and spend scored in fifths of the customers | `customers/CustomerSegments.java` |
| Possible duplicate orders: the same customer and amount minutes apart, compared item by item from the stock reservations | `order/DuplicateOrders.java` |
| Repair a running instance: process instance modification (terminate one element, activate another, from your own app), incident retry (set a variable, update the job's retries, resolve the incident) | `process/OpsProcessService.java` (`skipShipping`, `rerunAiReview`, `retryShipping`), `ops/RepairService.java` |
| Process instance migration: mapping instructions built from both versions' BPMN (same id and type), one instance at a time, Camunda's refusal shown as the reason | `process/OpsProcessService.java` (`migrateVersion`, `migrateToLatest`), `process/MigrationPlanner.java` |
| Bulk actions: batch operations (`newCreateBatchOperationCommand`: `resolveIncident`, `migrateProcessInstance` with mapping instructions) filtered by an exact list of instance keys, progress and per-instance results (`newBatchOperationGetRequest`, `newBatchOperationItemsSearchRequest`) | `process/BatchOperations.java`, `ops/BulkActionService.java`, `api/BulkController.java` |
| Decision insights: decision instance search and get (matched rules), counts per decision, decision tables read from the DRD XML (`newDecisionInstanceSearchRequest`, `newDecisionInstanceGetRequest`) | `process/DecisionInsights.java`, `api/DecisionController.java` |
| Shipping rates editor: DMN XML read from Camunda, edited and deployed as a new version, earlier versions deployed again (`newDecisionDefinitionSearchRequest`, `newDecisionRequirementsGetXmlRequest`, `newDeployResourceCommand`) | `shipping/ShippingRates.java`, `api/RatesController.java` |
| Cycle times: process instances by end date, end events matched to the instance end, step durations per element type (`newProcessInstanceSearchRequest`, `newElementInstanceSearchRequest`) | `process/CycleTimes.java`, `api/CycleTimeController.java` |
| What changed between versions: two BPMN documents compared element by element, element statistics of the older version (`newProcessDefinitionElementStatisticsRequest`) | `process/BpmnModel.java`, `process/VersionChanges.java`, `api/VersionChangesController.java` |
| Find instances: the process instance search's variable filter (`ProcessInstanceFilter.variables` with `eq`/`like`), the variable search with a value filter, `processInstanceKey in (...)` | `process/InstanceFinder.java`, `api/FindController.java` |
| Waiting longer than usual: active element instances per step type, each step's completed runs as its baseline (`newElementInstanceSearchRequest` with state, type, element and end date filters) | `process/SlowSteps.java`, `api/SlowStepsController.java` |
| Incidents by cause: every open incident (`newIncidentSearchRequest` with state ACTIVE, paged with the `after` cursor), grouped by process, step, error type and the message without ids and stack trace; each version's BPMN for the step names | `process/IncidentGroups.java`, `api/IncidentController.java` |
| Started and finished per hour or day: only the totals of process instance searches with `startDate` and `endDate` ranges; what was in progress is worked out back from now | `process/Throughput.java`, `api/ThroughputController.java` |
| Deployed resources: every process and decision model version (`newProcessDefinitionSearchRequest`, `newDecisionRequirementsSearchRequest`) and its XML, forms through the user tasks that show them (`newUserTaskGetFormRequest`), compared with the files in the app | `process/DeployedResources.java`, `api/DeployedController.java` |
| Fraud blocklist: addresses and domains that block an order or flag it, changed at run time and read by the e-mail check | `fraud/Blocklist.java`, `fraud/FraudService.java` |
| Supplier scorecard: answers in time, time to answer, price against the lowest quote, orders won | `suppliers/SupplierScorecard.java` |
| Returns report: share of delivered orders that came back, by reason and product | `returns/ReturnsReport.java`, `api/ReturnsReportController.java` |
| Sales report: orders and revenue per day, tier, country and source, compared with the days before | `order/SalesReport.java`, `api/SalesReportController.java` |
| Import of orders from a CSV file: a check first, all or nothing, and sending the same file twice places nothing twice (the order id is a hash of file and row) | `orderimport/OrderImport.java`, `process/OrderPlacement.java` |
| Tags on orders, and a list of every order with a tag; kept in the app, not in the process | `tags/OrderTags.java`, `api/TagController.java` |
| Order again: a new order filled in from an old one, with what can't be copied; placing it is an ordinary `POST /orders` | `order/OrderAgain.java`, `api/OrderAgainController.java` |
| Stock history: a row per change of a product's stock, written in the transaction that makes the change | `inventory/StockMovementEntity.java`, `inventory/InventoryService.java` |
| Delivery forecast: what became of the orders that were at the same step before, and how long they still took | `process/DeliveryForecast.java`, `api/ForecastController.java` |
| Two orders side by side: their element instances matched by step and by how often it ran | `process/OrderComparison.java`, `api/CompareController.java` |
| Alerts: a scheduled check reads a few values and keeps one alert per rule while the value is above its limit | `alerts/Alerts.java`, `alerts/AlertValues.java`, `api/AlertController.java` |
| Approvals report: completed user tasks with their dates and assignees, the decision from a process variable, the amount from the order | `process/ApprovalReport.java`, `api/ApprovalReportController.java` |
| A process in words, worked out from its BPMN: steps in the order of the flow, job types, timers, errors, conditions, undo | `process/Handbook.java`, `api/HandbookController.java` |
| Product demand: every order line the "Reserve stock" job recorded, also those it couldn't serve, grouped by product; how long the stock lasts at that rate | `inventory/ProductDemand.java`, `api/DemandController.java` |
| Receipt of a paid order: a page rendered by the app from the order, its stock lines, returns and support refunds, with its own print style | `receipt/Receipts.java`, `api/ReceiptController.java`, `static/receipt.css` |
| Team notes on orders: kept in the app's database, not in process variables, so no worker or customer message can see them and they outlive the instance | `notes/OrderNotes.java`, `api/NoteController.java` |
| Quick search: ids, numbers, addresses and codes in the app's tables; a process instance key is followed up to the instance that called it (`newProcessInstanceGetRequest`, `getParentProcessInstanceKey`) | `search/QuickSearch.java`, `api/SearchController.java` |
| One customer across orders, returns, cases, subscriptions and messages: the app's tables, plus where each running order is right now (active element instances and incidents) | `customers/CustomerService.java`, `api/CustomerController.java` |
| Try a decision: any version evaluated with your own inputs, or two versions compared (`newEvaluateDecisionCommand().decisionKey(...)`); the variables it needs read from the DMN, example values from the instance that evaluated it last | `process/DecisionTrial.java`, `api/DecisionController.java` |
| Timers: timer definitions from each version's BPMN, the element they wait on from the element instance search, expressions evaluated with the instance's variables | `process/TimerSchedule.java`, `api/TimerController.java` |
| Cluster: status, topology and usage metrics (`newStatusRequest`, `newTopologyRequest`, `newUsageMetricsRequest`), the client's configuration (`CamundaClient.getConfiguration()`) | `process/ClusterInfo.java`, `api/ClusterController.java` |
| Customer messages: the job key as deduplication id for "Notify customer" workers (`ActivatedJob.getKey()`), an outbox table with a unique job key | `notifications/Outbox.java`, `api/NotificationController.java`, `workers/NotificationWorker.java` |
| Path on the diagram: element instances per element, sequence flows taken, the BPMN of the instance's own version (`newProcessInstanceSequenceFlowsRequest`, `newProcessDefinitionGetXmlRequest`) | `process/InstancePath.java`, `api/PathController.java` |
| Moving to another step: process instance modification, activating an element with variables and terminating element instances in one command (`newModifyProcessInstanceCommand`), targets checked against the BPMN | `process/StepMover.java`, `api/ModifyController.java` |
| Process variables: variable search by scope, variable get, setting a local variable (`newVariableSearchRequest`, `newVariableGetRequest`, `newSetVariablesCommand(...).local(true)`) | `process/VariableInspector.java`, `api/VariableController.java` |
| Messages: message subscription and correlated message subscription search, correlating a message (`newMessageSubscriptionSearchRequest`, `newCorrelatedMessageSubscriptionSearchRequest`, `newCorrelateMessageCommand`) | `process/MessageSubscriptions.java`, `api/MessageController.java` |
| Job monitor: job search by type and state, counts, BPMN errors vs failures, job types read from the BPMN files (`newJobSearchRequest`) | `process/JobMonitor.java`, `api/JobController.java` |
| Timeline: element instance history across a process instance and its children, with durations and incidents (`newElementInstanceSearchRequest`, `newIncidentSearchRequest`) | `process/Timeline.java`, `api/TimelineController.java` |
| Task inbox: user task search across processes, claim/assign/unassign, priority and due date (`newUserTaskSearchRequest`, `newAssignUserTaskCommand`, `newUnassignUserTaskCommand`, `newUpdateUserTaskCommand`) | `process/TaskInbox.java`, `api/TaskController.java` |
| Process heatmap: process definition statistics per step (`newProcessDefinitionElementStatisticsRequest`, filtered to running instances or a time window), the element instance search sorted by start date for who waits longest, the BPMN diagram interchange drawn as SVG | `process/HeatmapService.java`, `api/HeatmapController.java`; `loadHeatmap`, `drawDiagram` in `static/dashboard.js` |
| Shipping carrier: a business rule task calling a decision requirements graph (two required decisions feed the carrier table), evaluating the graph from your own app, the decision instance search that explains what was decided | `src/main/resources/camunda/shipping-carrier.dmn`, `Task_ChooseCarrier` in `shipping-process.bpmn`; `process/ShippingDecision.java`, `api/ShippingController.java` |
| Photos on returns: Camunda's document store (`newCreateDocumentCommand` tied to the process instance, `newDocumentContentGetRequest`, `newDeleteDocumentCommand`), document references in a process variable, a `documentPreview` field in the user task form | `returns/ReturnPhotoService.java`, `api/ReturnController.java`; `inspect-return.form` |
| Event subprocess + compensation (refund) | `EventSubProcess_CancelOrder`, `Task_RefundPayment`; `workers/PaymentWorker.java` |
| BPMN error from a worker (`CamundaError.bpmnError`) | `workers/PaymentWorker.java` |
| Retries with backoff, then incident (`autoComplete = false`) | `workers/ShippingWorker.java` |
| One worker for many tasks via task headers | `workers/NotificationWorker.java` |
| Start instances, publish messages, query status (search API) | `process/OrderProcessService.java` |
| Order database (JPA + H2), idempotent writes | `order/OrderService.java`, `order/OrderEntity.java` |
| REST API, validation, error responses (ProblemDetail) | `api/OrderController.java`, `api/ApiExceptionHandler.java` |
| API security (HTTP Basic) + cross-site request protection | `config/SecurityConfig.java`, `config/SameOriginFilter.java` |
| Web dashboard (plain HTML/CSS/JS, no build step) | `src/main/resources/static/`, `api/DashboardController.java` |
| Complete a user task from your own app (approval, return inspection) | `process/OrderProcessService.java` (`completeOpenUserTask`), `process/ReturnProcessService.java` |

## Prerequisites

- **Java 21**, for example `winget install EclipseAdoptium.Temurin.21.JDK`
- **Maven 3.9+** (or IntelliJ IDEA, which bundles Maven)
- **Camunda 8 Run 8.8** (engine, Operate, Tasklist, connectors). Download it from the Camunda website (Self-Managed → Camunda 8 Run) and unzip it.
- Optional: **Camunda Desktop Modeler** to view and edit the `.bpmn`, `.dmn` and `.form` files
- Optional: **Docker Desktop**, for the process tests and for Docker Compose
- Optional: an **Anthropic API key**, for the AI risk review (without it, risky orders go to manual review)

## Run it

1. Start Camunda 8 Run. From this project folder:

   ```powershell
   .\scripts\camunda.ps1 start     # also: status, stop
   ```

   The helper expects Camunda 8 Run in `%USERPROFILE%\tools\camunda8-run-8.8.49\c8run-8.8.49`. Pass `-C8RunDir <folder>` or set `C8RUN_HOME` if yours is elsewhere.

   - Operate: http://localhost:8080/operate (login `demo` / `demo`)
   - Tasklist: http://localhost:8080/tasklist (login `demo` / `demo`)

2. Start this app. It deploys the processes, decision and form, then starts the workers on port **8081**:

   ```powershell
   mvn spring-boot:run
   ```

3. Open the dashboard at **http://localhost:8081/** and log in with `api` / `api-secret` (see below). Or use the API directly. Place an order (HTTP Basic auth, default `api` / `api-secret`):

   ```powershell
   $cred = New-Object PSCredential("api", (ConvertTo-SecureString "api-secret" -AsPlainText -Force))
   $body = @{ customerEmail = "anna@example.com"; amount = 250; items = @(@{ sku = "SKU-1"; quantity = 2 }) } | ConvertTo-Json
   $order = Invoke-RestMethod -Method Post -Uri http://localhost:8081/orders -Credential $cred -ContentType "application/json" -Body $body
   $order
   ```

4. Look at the order and its live process status, then confirm delivery:

   ```powershell
   Invoke-RestMethod -Uri "http://localhost:8081/orders/$($order.orderId)" -Credential $cred | ConvertTo-Json -Depth 5
   Invoke-RestMethod -Method Post -Uri "http://localhost:8081/orders/$($order.orderId)/delivery-confirmed" -Credential $cred
   ```

## Web dashboard

Open **http://localhost:8081/** and log in when the browser asks (`api` / `api-secret`, or your `APP_API_PASSWORD`). The page refreshes every 3 seconds and lets you:

- see the latest 200 orders with status, amount in EUR and USD and source (API or webhook), and summary counts and revenue over all orders
- filter by in progress, completed, not completed or waiting for restock, and search
- place a new order from a form, with one-click scenarios (happy path, out of stock, needs approval, VIP, card declined, shipping outage, suspicious e-mail, blocked customer)
- open an order to see where it is in the process (including the shipping child process), its incidents, and the AI risk review
- **approve or reject** orders waiting for approval, with a comment (the same as Tasklist, without leaving the page). The approval box shows who may decide, by when, how many reminders went out, and turns red once the task was handed over to the managers
- confirm delivery, cancel an order, or jump to the instance in Operate
- see a **live price preview** while filling in the order form (automatic deals plus the promo code), and the discounts on every order
- manage **promo codes** in the **Promotions & gift cards** tab (discount, minimum order, expiry, maximum uses)
- **issue gift cards** in the same tab, pay with one in the order form (the price preview shows what the gift card and the card pay), and see which orders used each card
- **request a return** for a delivered order, then follow it in the **Returns** tab: record that the parcel arrived, and inspect it (condition, accept and refund, or reject)
- **recall a product** from the **Inventory** tab and watch the recall: which running orders it stopped and which delivered customers got a free return
- **open a support case** for an order and handle it in the **Support** tab: refund part of the order, send a goodwill gift card or a replacement, schedule and log a call back, and close the case with a resolution
- see the **Heatmap** tab: any process's diagram, shaded by how many instances sit at each step (running now, last 24 hours or all time), with incidents in red; click a step to see the orders waiting there longest
- **repair a stuck order** from its details: retry a failed shipment, ship it by hand and skip the broken step, re-run the AI review, or move it to the newest process version; and move whole versions in the **Ops** tab, with the operator log of everything that was done
- see in the **Decisions** tab how often each DMN decision ran, which rules of its table matched (and which never do) and the results it gave
- **change the shipping rates** in the **Ops** tab: each change is deployed as a new version of the DMN, and any earlier version can be deployed again
- see what every **job worker and connector** is doing in the **Ops** tab: jobs working, retrying, out of retries, BPMN errors and done, per job type
- look at an order's **process variables** by scope and change one while its scope runs
- see which instances **wait for which message** (with the correlation key) in the **Ops** tab and in an order's **Messages** box, and send a message to the instance that waits for it
- see **how long** each process takes in the **Heatmap** tab: percentiles, by outcome, the slowest, running instances that take too long, and which steps the time goes to
- see **what changed** between two versions of a process (elements, settings, flows) and which running instances a migration couldn't map
- **find instances** of every process by a variable's value (an e-mail, a tracking number, a SKU) in the Ops tab, running or finished
- **move an order to another step**: end the active steps and start another one, with variables (process instance modification)
- see which instances are **waiting longer than usual** in a step, judged by that step's own history (Ops tab)
- group every open **incident by its cause**, see the instances each one stops and retry the orders among them in one go (Ops tab)
- **export orders as CSV** for a spreadsheet, filtered like the order list but over every order in the database (Orders tab)
- open **one customer**: everything they ordered, spent, returned and asked, where their running orders are now, and the messages they got (click an e-mail address, or **Customers…** in the Orders tab)
- see **what is deployed** in Camunda, whether it is still the file this app ships, and read or download any version (Ops tab)
- get a **daily ops digest** every morning (orders, incidents, overdue tasks, low stock), or send it now (Ops tab)
- run a **stock count**: one task per shelf, small differences corrected by themselves, big ones approved by a manager (Inventory tab)
- send every customer message to **your own URL as a webhook**, signed, with retries: **Outgoing webhooks** in the Ops tab
- **schedule an order** for later and cancel it until then: **Place later** in the order form
- see **how long people take** with their tasks, per kind of task and per person: **Wait times** in the Tasks tab
- see **who changed what**: every change made through the API or the dashboard, in the **Ops** tab
- sort customers into **segments** (Champions, Loyal, New, At risk, Lost, …) by when, how often and how much they bought: **Customers…** in the Orders tab
- find **orders placed twice** (a double click, a request sent again) and cancel the extra ones: **Duplicates…** in the Orders tab
- give the customer a **tracking page** that opens without a login: **Tracking link** in an order's details
- switch the dashboard between a **light and a dark theme**, or let it follow the system (the button next to Search; kept in the browser)
- **check the BPMN and DMN files** for job types without a worker, messages without a key, gateways that can't decide (Ops tab)
- keep a **fraud blocklist** of addresses and domains that block an order or send it to approval, without a deployment (Ops tab)
- **ask customers for feedback** after delivery and follow up by DMN: thanks, an apology code or a support case (Support tab)
- let customers **wait for a product that is out of stock** and tell them all when it is back (Inventory tab)
- **compare the suppliers**: who answers in time, how fast, at what price, and who gets the orders (Inventory tab)
- see **why orders come back**: the share returned, by reason and by product, what was paid back and how long a decision takes (Returns tab)
- see the **sales report**: orders and revenue per day, compared with the days before, by customer tier, country and source, with the best customers
- **import orders** from a CSV file: every line is checked first, then one process instance starts per line
- put **tags** on orders ("call-back", "vip-event") and list every order that has one
- **order again**: fill the order form from an old order, with a warning about recalled products or missing stock (order details)
- look up the **history of a product's stock**: every change with the order, purchase order or person behind it
- see a **delivery forecast** for a running order: when it will probably be delivered, and how many orders in its place were
- **compare** an order with another one: what differs, where their ways part, and which steps took longer (order details)
- get an **alert** on the **Ops** tab when there are too many open incidents, overdue approvals, failed orders or low products, or when Camunda doesn't answer
- see **how approvals go** under the task inbox: approved and rejected, by whom, how long it took, and how many were late
- read any process as a **handbook** in the **Heatmap** tab, or download all of them as one Markdown document
- see the **demand per product** in the **Inventory** tab: units shipped, missed for lack of stock and returned, and how long today's stock lasts
- open the **receipt** of a paid order, to print or save as PDF: discounts, how it was paid, and every refund since (order details)
- leave **team notes** on an order: who called, what was promised (order details; the list marks orders that have notes)
- **find anything** with **Ctrl+K**: an order, return, case, recall or subscription id, a tracking or payment number, an e-mail, a product, a code, or a process instance key from Operate
- **try a decision** with inputs of your own, on any version, or compare what two versions decide (Decisions tab)
- see **how many instances started and finished** per hour or day, and whether work piles up (Heatmap tab)
- see the **timers** waiting in running instances (Ops tab, and per order) and when each fires
- check the **cluster** in the Ops tab: status, brokers, partitions and their leaders, usage, and the job worker settings
- see what each customer was told in **Customer messages** (order details and Ops), sent once per job by the outbox even when Camunda hands a job out again
- see an order's **path on the diagram**: the steps it went through and the sequence flows it took, on the version it runs on, and the same for its shipping instance
- open an order's **Timeline**: every step with its start time and how long it took, the shipping steps it called, incidents (open or resolved) and the slowest steps
- work through **every open user task** in the **Tasks** tab: claim, hand over, change priority or due date
- start a **subscription** in the **Subscriptions** tab (with a 2-minute demo interval), see its next order date and the orders it placed, and skip, pause, resume or cancel it

The dashboard uses the same REST API as everyone else. Because the browser remembers your login, the app rejects requests that change data when they come from another website (CSRF protection); scripts and API clients aren't affected. To log out, close the browser.

### Order export

**Export…** next to the order search downloads orders as CSV (`GET /orders/export.csv`). It starts with the list's filter and search, adds a range of days, and shows how many orders match before you download.

- The list in the dashboard holds the latest 200 orders; the export runs the same filter in the database over all of them. Rows are written while they are read, so a big export doesn't have to fit in memory.
- Days count in your browser's time zone (`zone`), and the times in the file are in that zone too.
- The file is UTF-8 with a byte order mark, so Excel shows accents correctly. Text that starts with `=`, `+`, `-` or `@` gets an apostrophe in front: a customer can't smuggle a formula into your spreadsheet through an e-mail address.

### Customers

**Customers…** in the Orders tab finds a customer by part of their e-mail address. Clicking the customer of an order, case or subscription opens the same page for them:

- orders placed, what the completed ones paid, refunds from returns, support cases, and what is left on gift cards they received;
- their orders in progress with the step each one is at **right now**, read from Camunda (the latest 10), and whether it has an incident;
- open returns, cases and subscriptions, with links;
- a history of the latest 50 orders, the returns, cases and subscriptions, and the messages that were sent, newest first.

There is no customer table: a customer is an e-mail address, whatever its upper and lower case. The tier is the one on their latest order. "Spent" does not subtract refunds, and goodwill refunds from support cases are listed with the case, not under "Refunded".

### Quick search

**Ctrl+K** (or **Search** at the top) opens one box for whatever you have in your hand (`GET /search?q=`): an order, return, case, recall or subscription id, a tracking, payment, refund or return label number, an e-mail address, a product, a promo code or a gift card. Arrow keys choose, Enter opens.

- Part of the text is enough (at least 2 characters), in upper or lower case. Up to 5 of each kind are listed, exact matches first; when another field than the id matched, the result says which.
- A **process instance key** copied from Operate finds the order, return, case, recall or subscription it belongs to. The key of a called instance works too: the search follows the parent keys in Camunda, so a shipping instance leads to its order.

### Team notes

**Team notes** in an order's details (`GET` and `POST /orders/{id}/notes`) keep what the process doesn't know: who called, what was promised, why somebody waits.

- They live in the app's database and **not in process variables**. Variables are for data the process needs: every variable is copied to each job that fetches it, shows in Operate and Tasklist, and is gone from the running instance when it ends. A note can still be added to a finished or cancelled order.
- Customers never see notes. A note says who wrote it (the name typed, or else the login) and can be deleted, but not changed.
- The order list marks orders that have notes (✎). Opening such an order shows them straight away.

### Tags

A tag marks orders the team wants to find again, like `call-back` or `vip-event`. Add and remove tags in an order's details; the list next to the search box then shows every order with a tag, however old.

- "Call back", "#call-back" and "CALL_BACK" are the same tag: tags are lower case, with dashes for spaces. An order has at most 10.
- Like team notes, tags are **not process variables**. If a process should act on something (send VIP events by express, say), that belongs in a variable and a gateway, where the diagram shows it.

### Import orders

**Import…** above the order list places many orders from a CSV file. The file is checked as soon as you pick it; nothing is placed until you press the button.

```csv
customerEmail,amount,items,customerTier,shippingCountry,expressShipping
ana@example.com,49.90,SKU-1:2,STANDARD,DE,no
ben@example.com,120.00,SKU-1|SKU-3:2,VIP,AT,yes
```

- `customerEmail`, `amount` and `items` are needed. The others are `customerTier`, `paymentMethod`, `promoCode`, `shippingAddress`, `shippingCountry` and `expressShipping`. An unknown column is an error, because it is usually a typo.
- Files with semicolons (Excel in many countries) work too; there an amount may be written `49,90`.
- **All or nothing:** if a line is wrong, no order is placed (422 with the reasons).
- **Sending a file again is safe.** An order's id is a hash of the file and the line, so orders that exist are not placed a second time. If Camunda stops answering halfway, send the same file again for the rest. To place the same orders on purpose, change the file, for example with a column `batch`.
- Each line becomes its own process instance, started the same way as by `POST /orders` (`process/OrderPlacement.java`), with `import` as its source.

```powershell
Invoke-RestMethod -Method Post -Uri http://localhost:8081/orders/import/check -Credential $cred -ContentType "text/csv" -InFile .\orders.csv
```

### Sales report

**Sales…** above the order list shows the last 7, 30 or 90 days (`GET /reports/sales?days=30&zone=Europe/Berlin`).

- An order counts on the day it was **placed**, in your time zone. Its money counts once it is **completed**, so the last days still grow while their orders run.
- Revenue is what customers paid after discounts. What was paid back later (accepted returns and refunds from support cases) is shown next to it and not taken off, so both numbers stay visible.
- "Went through" is the share of completed orders among those that ended. For why the others did not, see the path and the incidents of the order.
- The numbers come from the app's database. Camunda keeps finished instances only for a limited time, and counting business figures there would end with it.

### Order again

**Order again** in an order's details opens the order form with that order's customer, items, amount and delivery (`GET /orders/{id}/again`). Nothing is ordered until you press **Place order**; then it goes through `POST /orders` like any other order.

- Products that were recalled or no longer exist are left out. The form says so, and also when there is not enough stock.
- Codes are not copied: a promo code may have run out since, and a gift card belongs to the order it paid.
- The new order is a new process instance on the **newest version** of the process, whatever version the old one ran on.

### Receipt

**Receipt** in an order's details opens a page to print or save as PDF (`GET /orders/{id}/receipt.html`; the same as data: `GET /orders/{id}/receipt`). It has the items, the discounts, what the gift card and the card paid, and what went back since: a cancelled order, accepted returns and refunds from support cases. The last line is what the customer paid in the end.

- Only a paid order has a receipt; otherwise the answer is 409. Orders in this demo have one amount and no price per item, so the receipt has none either, and it is not a tax invoice.
- The page escapes every text it shows, because addresses come from customers. Its style and script are files of their own: the app's content security policy allows none inside a page.

## Inventory

Stock lives in the app's database (`products` and `stock_reservations` tables). On first start the app creates demo products: `SKU-1` to `SKU-8` with stock, and `OOS-1`, `OOS-9`, `OOS-42`, which are discontinued with no stock.

- **Reserve:** each order line reserves stock in its own parallel job. The product row is locked while it's checked and updated, so parallel orders can never oversell. A line without enough stock is marked unavailable with a reason, such as "Only 3 in stock". If the product is still reordered, the order waits for the restock (see [Back-orders](#back-orders)); otherwise it ends as out of stock.
- **Release (compensation):** if the order doesn't go through (out of stock, rejected, card declined, or cancelled by the customer before shipping), Camunda runs the compensation handler **Release reserved stock** and the units go back on the shelf.
- **Use up:** when the order ships, its reservations become final and can't be released any more.
- **Restock:** when a reservation brings a product to its reorder level, the app publishes the `LowStock` message with the SKU as correlation key. That starts **restock-process**: ask the suppliers for quotes (see [Supplier quotes](#supplier-quotes)), order from the best one, wait for its delivery (a timer), then add the delivered units. Camunda starts at most one restock per SKU at a time, so many orders hitting the level at once still order only once. A reorder quantity of 0 means discontinued: never restocked.
- **Retries are safe:** every step is idempotent. Retried jobs don't reserve, release or add stock twice.

In the dashboard, the **Inventory** tab lists stock, reserved units and status (In stock, Low, Out of stock, Restocking, Discontinued, Recalled, with the quarantined units). You can start a restock, edit stock and reorder settings, add products, or recall a product. Below the products, **Stock report** shows the latest report (see [Stock report](#stock-report)), and **Supplier quotes** shows each restock's quotes and which supplier won, and why. Each order's details show its stock lines (Reserved, Shipped, Released or Unavailable).

### Product demand

**Product demand** in the Inventory tab (`GET /inventory/demand`) shows what customers wanted in the last 7, 30 or 90 days, the product most asked for first: units shipped, still reserved for running orders, **missed** because there wasn't enough stock, and returned.

- It counts the stock reservations: the "Reserve stock" job records every order line, also the ones it can't serve. Orders have no price per item, so this is about units, not money.
- **Stock lasts** divides what is on the shelf by the units shipped or reserved per day. The rate uses the days since the first order in the window (at least one), so a young shop isn't averaged over days when it didn't exist. It knows nothing about seasons, or about restocks on their way.
- Units missed are not in the rate: they say how much more could have been sold.

### Stock history

**History** next to a product (`GET /inventory/{sku}/movements`) lists every change of its stock: reserved for an order, put back because the order didn't go through, returned, delivered by the supplier, corrected by hand, or moved to quarantine by a recall. Each has the order, the purchase order or the person, and the stock afterwards.

- The entry is written in the same transaction as the change, under the same row lock. A retried job changes nothing and writes nothing, and the last entry always matches the stock.
- It starts with the first change after this feature was added. Older stock has no entries, and the dialog says what the stock was when the history began.
- Shipping an order is not a movement: its units left the shelf when they were reserved.

## Stock report

Nobody starts this process: Camunda does, every 5 minutes. **stock-report** looks at every product and tells purchasing what needs attention.

```
(Every 5 minutes) ──┐
                    ├→ [Collect stock figures] → <Anything to report?> ─yes→ [Send report to purchasing] → (Purchasing told)
(Report requested) ─┘                                    └─no→ (All fine)
```

1. **Every 5 minutes** is a **timer start event** with the time cycle `R/PT5M` (repeat forever, every 5 minutes). Camunda schedules it when the process is deployed and starts a new instance each time it fires. Deploying a new version replaces the old version's schedule. The cycle can't read process variables, because there is no instance yet, so it is a fixed value in the BPMN. Change it there (an ISO 8601 cycle such as `R/PT1H`) and redeploy.
2. **Report requested** is a second start event in the same process: the message `StockReportRequested`. The dashboard's **Run report now** button (`POST /stock-reports`) publishes it **without a correlation key**, so every press starts a new instance. That message also sets `reportTrigger` and `requestedBy`; an instance started by the timer has no variables at all.
3. **Collect stock figures** stores a report with these findings:
   - **Out of stock**: no units left, and whether a restock is running, the product is discontinued, or nobody reordered it.
   - **Low, not reordered**: at or below the reorder level without a restock, for example after editing the stock by hand.
   - **Low, restock running**.
   - **Not selling**: units in stock, but nothing sold for an hour (`APP_STOCK_REPORT_SLOW_AFTER`). A product counts from its last sale, or from its last stock change if it never sold.

   Recalled products are left out, because the recall process takes care of them.
4. **Anything to report?** is an exclusive gateway with a **default flow**: with no findings, the instance ends at **All fine**. Otherwise **Send report to purchasing** runs. A real system would e-mail purchasing; the demo logs the report and marks it as sent.

The app keeps the last 20 reports (`APP_STOCK_REPORT_KEEP`). On the dashboard's **Inventory** tab, **Stock report** shows the latest one: when it ran, whether the schedule or a person started it, a count per kind of finding, the products, and earlier runs. In Operate, the instances of **Stock report** show which start event began each one.

## Change the delivery address

Customers can change where the parcel goes while the order runs, until **Ship order** hands it to the carrier.

1. An order can come with a `shippingAddress` (`POST /orders`, the dashboard's new-order form, or the webhook). `register-order` stores it on the order.
2. `POST /orders/{id}/address` with `{"address": "New Road 5, 20095 Hamburg"}` publishes the message `AddressChangeRequested` with the order ID as correlation key. If the order already ended or the parcel already left, the API answers 409 straight away.
3. The message starts the event subprocess **Customer changes address**. It is **non-interrupting**: the order carries on where it is (waiting for approval, a back-order, payment…), and the subprocess can start again for every further change. This differs from **Customer cancels order**, which is interrupting and ends everything else.
4. **Change delivery address** locks the order row and applies the change, unless the parcel is already with the carrier. **Ship order** takes the same lock when it records the hand-over, so one of them is always first: either the change wins and the parcel goes to the new address, or the change sees the tracking number and is refused. The process then tells the customer (**address changed** or **too late to change**). The 409 from the API covers almost every late request; this check covers the race in between.
5. When the change is applied, the job returns `shippingAddress`. The variable already exists on the order's process instance, so the new value replaces it there, not just inside the subprocess. Operate shows the current address on the order.

Two things to know about variables here:

- **Message variables land on the process instance** (`requestedAddress` is a root variable). If two changes arrive at the same moment, both subprocess instances may read the later address: the last request wins.
- **A call activity copies the variables when it starts.** A shipping-process instance that is already running doesn't see a later change in its parent. That is why **Ship order** takes the address from the database, not from its variables. The order's `shippedTo` shows the address the parcel left with.

In the dashboard, the order details show **Delivery address** with a **Change address** field while it can still change, and how often it changed.

## Back-orders

An order with an item that's out of stock (or not in stock in that quantity) no longer has to be cancelled. If every missing product **can be waited for**, the order goes on back-order: the product exists, isn't recalled and is still reordered (reorder quantity above 0). Unknown, discontinued and recalled products still cancel the order at once.

1. **Place back-order** records which SKUs the order waits for and the **deadline** (`app.backorders.max-wait`, 7 days by default), and starts restock-process for each missing SKU. The items that are in stock stay reserved meanwhile.
2. **Notify customer: back-ordered** tells the customer, once. If the order has to wait again, it isn't repeated.
3. An **event-based gateway** waits for whichever comes first:
   - **Stock arrived** (message `StockArrived`, correlation key = `orderId`): **Resume back-order** forgets the lines that couldn't be reserved, and the order goes back to **Reserve stock**. If the delivery wasn't enough (another order took it, or the order wants more than one delivery brings), it waits again, with the **same deadline**.
   - **The deadline** (timer with `timeDate` = `backorderUntil`): the order is cancelled as out of stock, and the held items go back on the shelf (compensation).
4. **Who sends "Stock arrived"?** restock-process. After **Add delivered stock**, **Find orders waiting for it** looks up the running orders on back-order for that SKU, and a multi-instance send task publishes one `StockArrived` message to each. The restock doesn't need to know where those orders are in their process: the message reaches the order by its correlation key. It is buffered for 10 minutes (TTL), so an order that is just about to start waiting still gets it.
5. **Customers can still cancel** while waiting: the cancel event subprocess releases the held stock as usual.

In the dashboard, a waiting order shows **Waiting for restock** under its status, the **Waiting for restock** filter lists them, the details show what it waits for and until when, and the Inventory tab shows how many orders wait for each product.

## Fraud checks

Before the approval decision, every order goes through the **Fraud checks** sub-process. Not every check makes sense for every order, so an **inclusive gateway** picks them:

| Check | Runs when | Red flag | Blocks |
|---|---|---|---|
| E-mail address | standard customer (`customerTier != "VIP"`) | disposable mailbox (mailinator.com, yopmail.com, ...) | blocklisted domain (`APP_FRAUD_BLOCKED_DOMAINS`, default `blocked.test`) |
| Order velocity | 500 EUR or more | 5 or more other orders from the address in the last 10 minutes | |
| Gift card use | a gift card is used | the card already paid for another customer's order | |

1. The **split** starts every branch whose condition is true: none, one, two or all three, in parallel. If none applies, the **default flow** goes straight to the join. (An exclusive gateway would take only the first matching branch; a parallel gateway would take all of them.)
2. The **join** waits for exactly the branches that were started, no more.
3. A **blocklisted** address ends in a **terminate end event**. Inside an embedded sub-process, it cancels only that sub-process's other tokens (the checks still running) and the sub-process completes. The order process goes on.
4. Each check returns its result as its own variable (`emailCheck`, `velocityCheck`, `giftCardCheck`). The sub-process sets them to `null` in its **input mappings** and sums them up in an **output mapping** (FEEL): `fraudCheck = {signals: [...], blocked: ...}`.
5. **Blocked?** A blocklisted address or two red flags block the order: compensation undoes the stock and promo code, the customer is told, and the order ends as Rejected. One red flag goes to the approval DMN, whose new first rule sends the order to manual approval, **even for a VIP or a 20 EUR order**. The approval box shows the red flags.

### Model check

The **Ops** tab (and `GET /ops/model-check?severity=`) shows what is wrong in the app's own BPMN and DMN files, checked once when the app starts. Camunda refuses some mistakes when it deploys; most only show later, as an incident or an instance that waits forever:

| Rule | Severity | What it finds |
|---|---|---|
| `NO_WORKER` | error | A job type (task, message throw event, execution or task listener) that no `@JobWorker` of the app takes. Connector types (`io.camunda...`) and FEEL types are left out. |
| `NO_CORRELATION_KEY` / `UNKNOWN_MESSAGE` | error | A step that waits for a message without a correlation key, or for a message that isn't defined. A message start event needs no key. |
| `FLOW_WITHOUT_CONDITION` | error | A way out of an exclusive or inclusive gateway with no condition that isn't the default. |
| `UNKNOWN_DECISION` / `UNKNOWN_PROCESS` | error | A business rule task or call activity that calls a decision or process the app doesn't have. |
| `UNREACHABLE` / `DEAD_END` | error | A step no flow leads to; a boundary event with no way out. |
| `NO_DEFAULT_FLOW` | warning | An exclusive gateway without a default: if no condition is true, an incident. |
| `UNUSED_WORKER` | warning | A worker whose job type no BPMN uses: it polls Camunda for nothing. |
| `IMPLICIT_END` | warning | A path that ends without an end event. |
| `NO_NAME` / `DECISION_NOT_CALLED` | note | A step without a name; a decision no process calls (the app may evaluate it itself). |

A unit test (`ModelCheckTest`) runs the check on the app's files and fails on any error, so a broken model is found by `mvn test`, before it is deployed.

### Fraud blocklist
### Fraud blocklist

The **Ops** tab has a list that the fraud team changes while the app runs (`GET`, `POST /fraud/blocklist`, `DELETE /fraud/blocklist/{id}`). An entry is an address (`sam@example.com`) or a whole domain (`example.com`), and it either **blocks** the order or puts it on **watch**: a red flag, which sends the order to a person for approval. An entry can end by itself after 7, 30 or 90 days.

- The **E-mail address** check reads the list for every order it checks. An entry for the address wins over one for its domain, so a known good customer at a suspicious domain can be let through.
- Orders that are past the check when the list changes are not affected, and **VIP customers skip the e-mail check**: the inclusive gateway doesn't start it for them.
- The domains in `APP_FRAUD_BLOCKED_DOMAINS` still block. They are shown at the top and can only be changed in the configuration.
- Each entry counts the orders it caught, once per order also when Camunda retries the job.
- The list is data in the app, not in the process model or a DMN table: changing it needs no deployment, and the BPMN stays the same.

Try it in the dashboard with the **Suspicious e-mail** (approval) and **Blocked customer** (blocked) scenarios. Each order's details list the checks that ran and their results (`fraudChecks` in the API).

## Approval deadlines

A large order should not wait for approval forever. **Approve order** now has a deadline and keeps nagging until someone decides:

1. The user task is offered to the **candidate group** `approvers` and gets a **due date** (5 minutes by default). Both show in Tasklist.
2. An **execution listener** (event `start`, job type `approval-opened`) runs as the task opens, records the due date on the order and returns it as `approvalDueAt`, which the task's due date reads. A listener works like a service task, but it isn't a box in the diagram.
3. **Remind (up to 3x)** is a **non-interrupting boundary timer** with a **time cycle** (`="R3/" + approvalRemindEvery`, every 2 minutes). Each time it fires, a new token runs **Remind approvers** while the task stays open. A real system would e-mail the group; the demo logs it and counts the reminders.
4. **Not decided in time** is a second non-interrupting timer (`=approvalEscalateAfter`). **Hand over to managers** finds the open task and **updates** it: candidate group `managers`, priority 90. It also sets `approvalEscalated`, which the task's candidate group and priority read as FEEL expressions, so a second approval round (four-eyes rule) goes to the managers too. It is the same task with the same form and data. Only who sees it in Tasklist changes. Reminders after that go to the managers.
5. Whoever decides completes the task as before (Tasklist, the dashboard or `POST /orders/{id}/approval`). Completing it cancels the timers that haven't fired yet.

The timings come from `register-order` as process variables (`approvalRemindEvery`, `approvalEscalateAfter`), so they also apply to orders that start from the webhook. Set `APP_APPROVAL_REMIND_EVERY` and `APP_APPROVAL_ESCALATE_AFTER` (for example `10s` and `30s`) to watch it happen in a minute. The order's JSON has `approvalDueAt`, `approvalGroup`, `approvalReminders` and `approvalEscalatedAt`.

## Four-eyes approval

From 10,000 EUR (`APP_APPROVAL_FOUR_EYES_FROM`), one approver isn't enough: two **different** people must approve.

1. `register-order` returns `approvalRounds`: `[1]`, or `[1, 2]` from that amount.
2. **Approve order** is a **sequential multi-instance** user task over `approvalRounds`: round 2 opens only after round 1 is done. The **completion condition** `=approved = false` ends the rounds early, so one rejection is enough. Reminders, the hand-over and the due date cover both rounds, because the boundary timers sit on the whole multi-instance.
3. A **task listener** (event `completing`, job type `approval-four-eyes`) runs whenever someone completes the task, in Tasklist or through this app, before the completion counts. It reads the task's **assignee** (whoever claimed it in Tasklist, or the name given in the dashboard) and **denies** the completion if that person already decided the other round. A denied task simply stays open, and the API answers 409 with the listener's reason.
4. Orders with one round accept anyone, also without a name, like before.

In the dashboard, the approval box has a **Your name** field (remembered in the browser) and shows who approved so far. The API takes it as `approver`: `POST /orders/{id}/approval` with `{"approved": true, "approver": "Anna"}`. Through the API the app first assigns the task to that name (like claiming it in Tasklist), then completes it. Camunda's search data lags a moment behind the engine: right after round 1, the search can still return round 1's task, which no longer exists. The app then skips that task and searches again, so a decision sent at once gets a 409 (the four-eyes refusal, or "try again in a moment"), never a 502. In Tasklist, round 2 needs a second user: the same user completing both rounds is refused.

## Supplier quotes

A restock no longer orders blindly from one supplier. It asks three for a quote and takes the best answer that comes in time:

| Supplier | Price | Delivery | Answers within |
|---|---|---|---|
| ACME Wholesale | standard | standard (`APP_SUPPLIER_LEAD_TIME`, 20 s) | 2-4 s |
| Bolt Express | +20% | 0.4 × standard (8 s) | 1-3 s |
| Cargo Direct | -15% | 1.5 × standard (30 s) | 6-12 s |

1. **Plan restock** works out the quantity and opens a request for quotes (`rfqId`, one per restock). It also counts the orders on back-order for the product.
2. **Get a quote from each supplier** is a **parallel multi-instance subprocess**, with one instance per supplier. Each instance runs **Request quote**, then waits for the message `QuoteReceived` with the correlation key `rfqId:supplier`. That way each answer reaches exactly that supplier's instance.
3. Two things can end the waiting:
   - The **completion condition** `numberOfCompletedInstances >= quotesNeeded` (2 by default): as soon as enough quotes are in, Camunda cancels the instances still waiting.
   - The **quote deadline** (a boundary timer, 15 s): the restock goes on with whatever arrived.
4. **Collect quotes** closes the request. A supplier that answers after this is recorded as **Too late** (kept, not used). If nobody answered, the restock ends at **Not reordered (no quote)**, and the next order that hits the reorder level tries again.
5. **Decide what matters** is a DMN decision (`supplier-choice`). If customers are waiting for the product, it picks **fastest**; otherwise **cheapest**. A single quote is simply taken.
6. **Pick the best quote** is a FEEL script that sorts the quotes by that rule. **Create purchase order** orders from the winner, and the delivery timer uses that supplier's delivery time.

In practice: ACME and Bolt answer first. Cargo is the cheapest, but it's usually too late. With nobody waiting, ACME wins on price. With a back-order waiting, Bolt wins on speed, so the waiting customer gets the item sooner.

Suppliers answer through the API, `POST /quotes/{rfqId}/{supplier}` with `{"unitPrice": 4.5, "leadTimeSeconds": 30}`. The three suppliers are simulated by the app, which calls the same code as that endpoint. To be the supplier yourself, start the app with `APP_SIMULATE_SUPPLIERS=false`, start a restock, and answer within the deadline (or don't, and watch the deadline path).

### Suppliers compared

Under the quotes in the **Inventory** tab (`GET /suppliers/scorecard?days=30`), from the requests closed in that time:

- **Price above lowest** compares only quotes of the same request. Average prices would mislead, because the suppliers are not always asked for the same products.
- **Answered in time** depends on the process as much as on the supplier: the request closes after 2 answers, so a supplier that is cheap but slow to answer (Cargo Direct) is usually too late. Its late quote is kept and shown, and the time to answer includes it. To give it a chance, raise `app.quotes.enough` (`APP_QUOTES_ENOUGH`) or `app.quotes.deadline`.
- The line above the table says what choosing speed over price cost. That choice is the decision **supplier-choice**, so the number shows what changing that table would be worth.

## Back-in-stock waitlist

A customer can wait for a product that is out of stock (**Inventory** tab, or `POST /waitlist` with `{"sku": "SKU-3", "email": "sam@example.com", "days": 30}`). Each waiting customer is an instance of **waitlist-process**:

1. **Notify customer: on the waitlist** confirms it, with the date the wait ends.
2. An **event-based gateway** waits for whichever comes first:
   - **ProductBackInStock**: every 5 seconds the app looks for waiting customers whose product can be sold again (in stock and not recalled), and publishes this message **once per waiting customer**, oldest first. The correlation key is the `waitlistId`, not the SKU: a message is correlated to at most one instance of a process, so one message per SKU would tell only one customer.
   - **WaitlistLeft**: the customer left (`DELETE /waitlist/{id}`). Nothing is sent; the end is only recorded.
   - The **timer** at `waitUntil` (an absolute date, set when joining): the wait ends and the customer is told they can join again.
3. The messages have a **time to live** of one hour, so a product that comes back while the instance is still confirming the sign-up isn't missed: the message waits for the gateway. They also have a **message id** (`ProductBackInStock:<waitlistId>`): if the app publishes twice (it crashed before noting the first), Camunda keeps one.

Joining is refused (409) for a product that is in stock (it can be ordered now), discontinued, or that the same address already waits for. Everybody waiting is told at the same time, also when fewer items came back than people wait: like a real shop's e-mail, it's a hint and not a reservation.

## Customer feedback

After every delivered order the customer is asked how it went. This is **feedback-process**, a process of its own: order-process doesn't call it.

1. When "Notify customer: order completed" sends its message, the app publishes **OrderDelivered** with the order id as correlation key. That message starts feedback-process (a **message start event**). While an instance for the order runs, a second message with the same key starts no second one, and the message has a time to live of 0: kept for later, it would start a new instance as soon as the first one ends.
2. A timer waits `askAfter` (`APP_FEEDBACK_ASK_AFTER`, 20 seconds in the demo, a day in a real shop), then **Ask for feedback** sends the question.
3. **Wait for the answer** is a **receive task** for the message **FeedbackGiven** (`POST /orders/{id}/feedback` with `{"rating": 4, "comment": "..."}`, or **Record** in the **Support** tab). Its **boundary timer** (`APP_FEEDBACK_ANSWER_WITHIN`, 7 days) ends the wait without a reminder.
4. **Decide the follow-up** is the DMN table **feedback-followup** (FIRST hit policy): 1 star, or 1-2 stars from a VIP → **CASE**; 2-3 stars → **APOLOGY**; otherwise **THANK**. Its single output is the string itself, so the gateway reads `followUp = "APOLOGY"`.
5. An apology creates a single-use code `SORRY-<order>` for 10% off, valid 60 days. A case opens a support case for the order, which starts **support-case**: the agent sees it in the Support tab. If the order already has an open case, that one is used.

The Support tab shows the stars given, the answer rate and the follow-ups. A rating can be given once (409 after that, or when the time is over).

## Daily ops digest

**ops-digest** starts by itself **every day at 07:00 UTC**: its timer start event has the cron expression `0 0 7 * * *` (seconds, minutes, hours, day, month, weekday), where stock-report uses an ISO 8601 interval (`R/PT5M`). A second start event, the message `OpsDigestRequested` without a correlation key, is **Send digest now** in the Ops tab (`POST /ops/digests`).

1. **Collect the figures** counts since the last digest (at most a week; the first covers a day): orders placed, completed (with their totals) and failed; and as they are now: running orders, open incidents, open and overdue user tasks, products at their reorder level, webhook deliveries that gave up, stock counts waiting for a manager. It stores the digest once per process instance, so a job that comes again changes nothing.
2. **Needs attention?** Each figure that needs someone becomes a line ("1 open incident (look at them in the Incidents tab)"). With any, **Send: needs attention**; without, **Send: all quiet**. Both tasks have the job type `ops-digest-send`; the task header `template` (`OPS_DIGEST_ATTENTION` or `OPS_DIGEST`) tells the worker which message to send, through the outbox to `APP_DIGEST_RECIPIENT`. Like every customer message, it also goes to the outgoing webhooks that want it.

## Stock counts

The stock in the app drifts from what is on the shelves: breakage, theft, a wrong delivery. **Start a count** in the Inventory tab (`POST /stock-counts` with `skus`, or none for every product that isn't recalled) starts **stock-count**:

1. **Count the shelf** is a **parallel multi-instance user task** over `skus`: one task per product, all open at once, for the candidate group `warehouse`. They're in the Tasks tab and in Tasklist. Each is completed through `POST /stock-counts/{id}/lines/{sku}` with `counted`; the app adds `books`, the stock it had at that moment, so orders during the count don't look like differences. Two input mappings (`counted = null`, `books = null`) make both variables **local** to each task: without them, parallel completions would write the same process variable and overwrite each other. `outputElement = {sku, counted, books}` collects every shelf into `counts`.
2. An **interrupting boundary timer** on the multi-instance body (`countWithin`, `APP_STOCK_COUNT_WITHIN`, 8 hours): if not every shelf is counted in time, all open tasks end and the count **expires**. Nothing is corrected.
3. **Compare with the books** returns `anyDifference` and `needsApproval` (a difference of at least `APP_STOCK_COUNT_APPROVE_FROM`, 5 units, up or down).
4. **Differences?** No difference: **stock matches**. Big ones: **Approve the corrections**, a user task for `managers` (`POST /stock-counts/{id}/approval` with `approved`). Small ones (the default flow), or approved: **Correct the stock** changes each product by its difference as a `CORRECTED` stock movement, applied to the stock as it is now, each line once even if the job comes again.

## Outgoing webhooks

Other systems can hear what happens to orders without asking: add a URL in the Ops tab (`POST /webhooks` with `url` and `events`, the message templates it wants, e.g. `ORDER_COMPLETED`; none means all). Every customer message the app sends from then on (every row of the outbox) that the URL wants goes there as a `POST`:

```json
{"deliveryId": "DLV-…", "event": "ORDER_COMPLETED", "subjectType": "ORDER", "subjectId": "ORD-1A2B3C4D", "text": "Order ORD-1A2B3C4D was delivered. Thank you!", "at": "…"}
```

with the headers `X-Webhook-Event`, `X-Webhook-Delivery`, `X-Webhook-Attempt` and `X-Webhook-Signature: sha256=<hex HMAC-SHA256 of the body>`. The secret is in the answer to `POST /webhooks` and nowhere else later. The body has no e-mail address.

Each message to each URL is an instance of **webhook-delivery**, so you can follow every attempt in Operate:

1. **Send the webhook** (job `webhook-deliver`) POSTs once (5 s timeout, redirects aren't followed) and returns `delivered`, `retryable`, `attempt` and `retryAfter`. It doesn't fail when the receiver does; job retries and incidents are only for the app's own problems.
2. The gateway **Delivered?** ends, or, if waiting may help (no answer, 5xx, 408, 429) and `attempt < maxAttempts`, goes to the **timer** `timeDuration = retryAfter` (2, 4, 8, 16… seconds, at most 60) and **loops back** to sending. Anything else takes the **default flow**: **Record: gave up**.

Retries in the model rather than in the job: each attempt and wait is a step you can see, the backoff is data, and a receiver that is down for an hour isn't an incident for an operator. `APP_WEBHOOKS_MAX_ATTEMPTS` (5) sets the attempts.

The app looks for new messages every 3 seconds (`APP_WEBHOOKS_CHECK_EVERY`) and starts the deliveries. One message gets one delivery per URL however often it's looked at (a unique key on endpoint and message), and a message isn't skipped when Camunda can't be reached for a moment. **Stop** (`DELETE /webhooks/{id}`) stops new deliveries; those under way finish.

To try it, the app has a receiver of its own: `POST /webhook-test/{name}` (no login, like any receiver) answers 204, or 503 to the first `failFirst` attempts of each delivery; `GET /webhook-test/{name}` shows what came in. Add `http://localhost:8081/webhook-test/demo?failFirst=2` and place an order: the delivery tries three times.

## Scheduled orders

**Place later** in the order form (`POST /scheduled-orders` with `placeAt` and the same `order` body as `POST /orders`) keeps the order and lets Camunda place it at that time. Each one is an instance of **scheduled-order**:

1. **Notify customer: order scheduled.** The order is checked right away, like `POST /orders` does (a recalled product or an unknown code is 400 now, not later).
2. An **event-based gateway** waits for whichever comes first: the **timer** `timeDate = placeAt` (an absolute date from a variable: the engine keeps the wait, a restart of the app changes nothing), or the message **ScheduledOrderCancelled** keyed by `scheduleId` (`POST /scheduled-orders/{id}/cancel`, 202; 409 once the time has come or it has ended).
3. **Place the order** checks it again, because things change: a product may have been recalled or a code used up. Then it places it like `POST /orders`, with source `scheduled`. If it can't, the worker throws the **BPMN error** `PLACE_REFUSED` and an **error boundary event** takes the other way: the customer is told why. That's a business outcome, not an incident.
4. Placing twice is safe: the order id is chosen and saved before placing, and an order that already has a process instance isn't placed again.

`placeAt` must be at least 10 seconds and at most a year ahead. The Orders tab lists the waiting ones above the table, with **Cancel**, and those that ended in the last hour. `GET /scheduled-orders` gives the waiting ones (soonest first) and the latest that ended.

## User task wait times

**Wait times** in the Tasks tab (`GET /ops/task-times?days=7`) answers "how long do customers wait for a person?" for every kind of user task of the app (approve order, inspect returned item, call the customer), from Camunda's user task search:

| Column | Means |
|---|---|
| Finished | Tasks completed in the period |
| Typical, 9 in 10 within | Half and nine in ten of them took this long or less, from the moment Camunda created the task until it was completed (so including the time nobody had claimed it) |
| Late | Completed after their due date |
| Open now, waiting longest | Tasks open right now, how many of them nobody has claimed and how many are overdue, and how long the oldest has been waiting |

Below it, the same per person (the assignee at completion, or of the open tasks). The search reads at most 2,000 finished and 2,000 open tasks; the answer says `sampled` when there were more. The approvals report above it goes deeper into approvals only: rounds, four eyes, decisions.

## Change history

The **Ops** tab's **Change history** (`GET /activity`) lists every change made through the API or the dashboard, newest first: when, who (the logged-in user), from where (`dashboard` when the browser sent an `Origin` or `Sec-Fetch-Site: same-origin`, otherwise `api`), the endpoint, what it was about and the answer, also when it was refused.

- A Spring MVC `HandlerInterceptor` writes the entry after the answer, so it knows the status. It takes every `POST`, `PUT`, `PATCH` and `DELETE` that reached a controller, except those that only read: quotes, counts, the CSV check, trying a decision.
- **About** is the first path variable (the order, return, product, code…) or, for something new, the id at the end of the `Location` header: `POST /orders` shows the order it placed.
- What was sent isn't kept: bodies can hold addresses and payment details. The endpoint and the subject say what was changed; the order's history and the operator log say how.
- Search finds text in the subject, the path and the action (`?q=ORD-1A2B3C4D`, `?q=promo`); `?failed=true` shows only refused changes; `?before=<id>` pages back. Entries older than `APP_ACTIVITY_KEEP_DAYS` (90) are removed once an hour.
- Writing the entry can't make the change fail: if the database refuses it, the app logs a warning.

## Customer segments

**Customers…** in the Orders tab shows, above the customer list, how many customers are in each segment and what they spent (`GET /customers/segments?days=365&members=10`). Click a segment for its customers, those who spent the most first.

Each customer with a completed order in the period gets three scores from 1 to 5, the fifth of the customers they're in (upper and lower case in the address don't matter):

| Score | Counts |
|---|---|
| **R**ecency | how long ago the last completed order was (5: the most recent fifth) |
| **F**requency | how many completed orders |
| **M**oney | how much they paid for them |

The first segment that fits wins: **Champions** (R, F and M at least 4), **Loyal** (F at least 4, R at least 3), **New** (R at least 4, one order), **Promising** (R at least 4), **At risk** (R at most 2, F at least 3), **Lost** (R at most 2), **Needs attention** (the rest). Customers whose orders all failed or still run aren't scored; the report counts them as `noPurchase`.

Scores compare customers with each other, so they say who is better than whom, not whether anyone is good: in a shop where everybody ordered once, frequency is 1 for all.

## Possible duplicate orders

**Duplicates…** in the Orders tab (`GET /orders/duplicates?days=7&withinMinutes=10`) lists orders that look like one order placed twice: the same customer (upper or lower case doesn't matter) and the same amount, each placed at most `withinMinutes` after the one before. A double click or a request sent again by a client after a timeout looks like this.

- **Same items** marks a group whose orders reserved the same products in the same numbers (from the stock reservations); **other items** is the same amount by chance, or a changed mind.
- Later orders of a group that are still running can be **cancelled** right there: that publishes `CancelOrder`, as the Cancel button of an order does, and a card that was charged is refunded.
- Subscription orders repeat on purpose and are left out.

`POST /orders` itself can't tell a duplicate from a second order: each call gets a new order id. That's why the list is for a person to judge.

## Customer tracking page

**Tracking link** in an order's details copies a link like `/track.html?order=ORD-1A2B3C4D&t=Xk3...` and opens it. The customer needs no login and no account:

- The `t` in the link is a signature of the order id (HMAC-SHA256, 16 characters). Only who got the link can open the page; changing the order id in it gives "We can't find this order". A wrong signature and an unknown order give the same 404, so order ids can't be tried out.
- The page shows what the customer may see: where the order is (received, paid, shipped, delivered, or why it stopped), the total, the carrier and tracking number, and every message sent about the order. No e-mail address and no street.
- The signing key is `APP_TRACKING_SECRET`. Without it the key is derived from the API password, so links keep working after a restart and stop working when the password changes.
- `/track.html`, `track.js`, `track.css` and `GET /track/{id}` are the only pages besides the health check that need no login. The page refreshes itself every 20 seconds until the order has ended.

## Promotions

Every order is priced right after it's registered, before stock is reserved:

1. **Find automatic promotions** is a business rule task that calls the DMN table `order-promotions`. It uses the **COLLECT** hit policy, so every matching rule adds a promotion (the approval table uses FIRST, where one rule wins). The demo rules: VIP customers 10% off, orders from 500 EUR 5% off, 5 or more items 15 EUR off. To change the deals, edit the table and redeploy.
2. **Price order** adds the customer's promo code and works out the total:
   - the single best percentage applies (percentages don't stack, so a code only counts if it beats the automatic one)
   - fixed amounts add up
   - the discount never exceeds the order amount
3. **Pay with gift card** and **Charge card** pay the total (see [Gift cards](#gift-cards)), and returns refund what the customer actually paid.

Promo codes live in the database and are managed in the dashboard's **Promotions** tab or the API: percentage or fixed amount, optional minimum order, expiry date and maximum number of uses. Demo codes: `WELCOME10`, `SAVE20` (from 100 EUR), `FLASH30` (first 3 orders), `SUMMER15` (expired).

- A code that can't be used (unknown, inactive, expired, below the minimum order, used up) is refused when the order is placed (400, with the reason on `promoCode`).
- A code is used up only if it lowered the price. Parallel orders can't use a limited code more often than allowed (the code row is locked).
- If the order fails (out of stock, rejected, card declined) or is cancelled, the compensation handler **Release promo code** gives the use back. It runs from the same compensation throw events that release the stock, without any extra wiring.
- The order form's price preview calls `POST /promotions/quote`, which evaluates the same DMN table in Camunda without starting a process, so the preview and the real price always agree.

## Gift cards

A gift card is a code (like `GC-AC3D-K7MN`) with a balance in EUR. Issue one with `POST /gift-cards` or **Issue gift card** in the dashboard, then enter the code when placing an order. Codes avoid look-alike characters (0/O, 1/I/L, 2/Z, 5/S, 8/B), because customers type them from a printed card.

Paying is now two steps that must both succeed, a small **saga**:

1. **Pay with gift card** (after approval) takes what it can from the card: the whole total if the balance covers it, otherwise the whole balance. It sets `cardAmount`, the rest to pay. Orders without a gift card take nothing here.
2. **Rest to pay by card?** If the gift card paid everything, the card isn't charged at all. Otherwise **Charge card (the rest)** charges `cardAmount`.

Each step has its own compensation handler, so the existing undo events handle every failure without extra wiring:
- **Card declined** for the rest: **Give gift card balance back** runs, together with releasing the stock and the promo code.
- **Cancelled** or **recalled** order: the gift card balance comes back, and the card is refunded if it was charged.
- **Return refunded:** the part paid with the gift card goes back on the gift card, and only the rest is refunded to the card (`giftCardRefund` on the return).

The code is checked when the order is placed (400 on `giftCardCode` if it's unknown or empty). The balance can still change before the order pays; the step takes what is left then. Every balance change is a booking (issued, redeemed, restored, return credit), at most one of each kind per order, so a retried job or a second compensation changes nothing. Two orders paying with the same card at the same time can't spend the same balance (the card row is locked).

## Product recall

A recall shows a **signal**. A message goes to one waiting process instance, matched by its correlation key. A signal goes to **every** instance that waits for it, and the sender doesn't need to know who they are.

Recalling a product (`POST /inventory/{sku}/recall` with a reason, or **Recall** in the dashboard's Inventory tab) marks it as recalled at once: it can't be ordered (400) or restocked (409) any more, and its stock and reorder settings are frozen (409 on `PUT /inventory/{sku}`; renaming still works). Then **recall-process** runs:

1. **Quarantine shelf stock:** the units on the shelf are taken out of sale. From now on, units that come back (released by a stopped order, returned by a customer, or a supplier delivery that was already on its way) also go to quarantine, never back on the shelf.
2. **Stop running orders:** a signal throw event broadcasts `ProductRecalled` with the SKU and the reason. Every running order-process instance receives it in a **non-interrupting** event subprocess, so orders without the SKU just carry on. An order that contains the SKU copies the recall details to its own variables (the signal's variables only exist inside the event subprocess) and throws the BPMN error `ORDER_RECALLED`. That starts an **interrupting** error event subprocess, which ends the order wherever it was (waiting for approval, being shipped, and so on). It runs the same compensation as a cancel (refund if charged, release stock, give the promo code back) and tells the customer. The order ends as Cancelled, with `recalledSku` set.
3. **Find delivered orders:** delivered orders have no running instance, so a signal can't reach them. The process looks them up in the database instead.
4. **Send recall notice, open free return:** a parallel multi-instance task, one job per delivered order. Each one opens a free return (reason `PRODUCT_RECALL`, the return window doesn't apply) and starts its return-process. Accepted recall returns are refunded in full, and the units go to quarantine. If the order already has another return, the customer gets the notice only.
5. **Close recall.**

Every step is idempotent. A retried job doesn't quarantine twice, send a second notice or open a second return. The signal is fire-and-forget: recall-process doesn't wait for the orders it stopped. `GET /recalls/{id}` shows which orders it stopped and which notices it sent, with each free return's current status.

## Returns

A delivered (completed) order can be returned within the **return window** (14 days after delivery by default). The whole order is returned. Requesting a return starts **return-process**:

1. **Return label:** the app creates a label and sends it to the customer. Status: Awaiting item.
2. **Wait for the parcel or the deadline** (event-based gateway): whichever comes first wins. When the warehouse records that the parcel arrived (the `ReturnItemReceived` message, correlated by return id), the process moves on. If nothing arrives before the shipping deadline (14 days by default), the return expires and the customer is told. An expired return can be requested again while the window is still open.
3. **Inspect returned item** (user task with the `inspect-return` form, in Tasklist or the dashboard): the warehouse picks the condition (as new, used, damaged), accepts or rejects, and can add a note.
4. **Accepted:** the order amount is refunded. Items in sellable condition go back in stock; damaged items don't. **Rejected:** no refund, and the customer gets the note.

### Why orders come back

Under the list in the **Returns** tab (`GET /reports/returns?days=30`): which share of the delivered orders came back, for which reasons, what became of those returns, and which products they were about.

- It takes the orders **delivered** in the period and looks at the returns of exactly these orders. Dividing this month's returns by this month's orders would mix two groups, because a return comes days after its order.
- Only **refunded** returns count against a product. A return is of the whole order in this demo, so every item of the order counts as returned; for an order with several products that says nothing about which one was the problem.
- The time from request to decision includes the parcel's way back. The process heatmap shows how much of it is the inspection.

### Photos

The customer can attach up to **5 photos** (JPEG, PNG, GIF or WebP, 5 MB each) while the return is open: in the return dialog, under **Photos** in the return's detail, or with `POST /returns/{id}/photos` (multipart, field `file`).

- The picture goes to **Camunda's document store** (`newCreateDocumentCommand`, linked to the return's process instance, kept 90 days). The app saves only the document reference (store, id, content hash) in its `return_photos` table.
- The return instance gets the variable `damagePhotos`: the list of document references. The **Inspect returned item** form shows them with a `documentPreview` field (`"dataSource": "=damagePhotos"`), so the warehouse sees the photos in Tasklist next to the condition and decision.
- The dashboard shows thumbnails that the app streams from the store (`newDocumentContentGetRequest`), so the browser never needs Camunda credentials.
- Only real pictures are accepted: the app checks the first bytes, not the file name or the browser's content type, renames the file to match, and serves it with `X-Content-Type-Options: nosniff`.
- Once the inspection decided (refunded, rejected or expired), the photos stay but can't be added or removed (409).

Camunda 8 Run keeps documents **in memory**: after it restarts, older photos are listed but show "No longer in Camunda's document store" (410 from the API). A production cluster configures a persistent store (AWS S3, Google Cloud Storage, Azure Blob or a local folder).

An order has at most one return (unless the earlier one expired). Refund and restock are idempotent: a retried job never refunds or restocks twice. Return statuses: Requested, Awaiting item, Inspecting, Refunded, Rejected, Expired.

## Support cases

When a customer complains about an order, an agent opens a **support case** (from the order in the dashboard, or `POST /orders/{id}/support-cases`). That starts **support-case**, whose middle is an **ad-hoc sub-process**: its activities have no sequence flows, so nothing runs in a fixed order. The agent picks the steps, in any order, as often as needed:

| Step | Activity | Rule |
|---|---|---|
| Refund | **Refund customer** (service task) | Only a paid order, and all refunds of the order (a return's refund, earlier support refunds) add up to at most what was paid |
| Goodwill gift card | **Send goodwill gift card** (service task) | Issues a gift card to the customer; at most 50 EUR per case |
| Replacement | **Send replacement** (service task) | Only once the order shipped |
| Call back | **Call the customer** (user task for group `support`, in Tasklist or the dashboard) | One call back waiting at a time |
| Close | **Close case** (service task) | Needs a resolution; the customer is told |

How it works:

1. Picking a step (`POST /support-cases/{id}/steps`) records it in the database, then activates the matching activity of the running ad-hoc sub-process through the API (`newActivateAdHocSubProcessActivitiesCommand`, with the sub-process's element instance key). The step's id and amount are passed as **local variables of that one activation**, so two refunds running at the same time each see their own.
2. A case can start with steps already running: the sub-process's `activeElementsCollection` is `=initialSteps`, which the app sets when it starts the case. A **late delivery** starts with a call back; other topics start empty, and the empty sub-process simply waits for the agent.
3. **Close case** returns `caseClosed = true`, which fulfils the sub-process's **completion condition** (evaluated each time one of its activities completes). Because `cancelRemainingInstances` is true, Camunda then cancels whatever is still running, such as a call back nobody made, and the process carries on: it tells the customer the resolution.

The workers write their outcome (refund id, gift card code, tracking number) to the database, not to process variables: a job's result variables are written to the process instance's root scope, where two refunds running side by side would overwrite each other. The rules are checked when the agent asks (so the API answers 409 at once) and again when the job runs. Every step is idempotent, so a retried job never refunds or issues a gift card twice. A return of the same order refunds only what support hasn't refunded yet.

An order has at most one open case; after it's closed, a new one can be opened. Case statuses: Open, Closing, Closed. Step statuses: Running, Done, Refused (the rule check when the job ran said no), Cancelled (still waiting when the case closed).

### Let Claude handle a case (agentic orchestration)

Tick **Let Claude handle it** when you open a case (or send `"handler": "CLAUDE"`), and the app starts **support-case-ai** instead. Its middle, **Claude handles the case**, is an ad-hoc sub-process run by Camunda's **AI Agent connector** (job type `io.camunda.agenticai:aiagent-job-worker:1`). Nobody picks the steps: Claude does.

How it works:

1. The connector reads the activities inside the sub-process from the BPMN and offers them to Claude as **tools**. An activity's documentation is the tool's description; every input written as `fromAi(toolCall.amount, "...", "number")` becomes a parameter Claude fills in.
2. Claude reads the case (the prompt has the topic and what the customer said) and calls tools, several at once if it likes. The connector activates each called tool in the ad-hoc sub-process, with `toolCall` (Claude's arguments) and an empty `toolCallResult` as **local variables of that activation**.
3. Each tool's worker (`workers/SupportAgentWorker.java`) answers with `toolCallResult`. Because that variable is local to the activation, two tools running side by side each answer in their own scope. The sub-process's `outputCollection` gathers the answers into `toolCallResults`, and the connector sends them to Claude for its next turn.
4. When Claude answers without calling a tool, the connector completes the sub-process. Claude's answer (`agent.responseText`) becomes the resolution, and the customer is told.

The tools run the **same rules as a person's steps** (`SupportCaseService.request`): at most what was paid refunded, at most 50 EUR goodwill per case, a replacement only after shipping. A step the rules refuse doesn't fail: it answers `{"status": "REFUSED", "reason": "..."}`, so Claude can choose something else. **Look up the case** tells Claude these limits up front. Each step's id comes from the job key (`ACT-AI-<key>`), so a job that Camunda hands out again doesn't refund twice.

**Call the customer** is a user task, the same as in a person's case. Claude asks for a call and waits. You log it in the dashboard ("Log call") or complete it in Tasklist, and what was agreed goes back to Claude as the tool's result. Picking steps by hand in a Claude case is refused (409), because Claude's sub-process decides what runs.

**If Claude can't run** (no API key, API errors after one retry), the connector's error expression throws the BPMN error `AI_UNAVAILABLE`. The boundary event hands the case to a person: the app starts **support-case** for it, and the case goes on like any other. A missing key is mapped at once, because the connector never retries a missing secret. Claude needs `ANTHROPIC_API_KEY` in the connectors runtime: see [AI risk review](#ai-risk-review-optional).

Tested by `SupportAgentWorkerTest` (the tools against the database), `SupportCaseServiceTest`, `SupportApiTest`, and two process tests in `OrderProcessTest` that play the AI Agent connector's part: one has two tools in parallel and then the answer, the other the hand-over. Those two need Docker.

## Ops repair tools

Things go wrong in running processes: a step keeps failing, a step needs to run again, or the process was improved and the old instances should follow. Camunda lets an operator change a running instance through the API. The order details have a **Repair** box that offers only what fits where the order is right now (`GET /orders/{id}/repair`), and `POST /orders/{id}/repair` carries one out:

| Repair | When it's offered | What happens in Camunda |
|---|---|---|
| Retry shipping (`RETRY_SHIPPING`) | "Ship order" ran out of retries and has an incident | Sets `simulateShippingOutage = false` on the shipping instance, gives the job 3 retries again (`newUpdateRetriesCommand`) and resolves the incident (`newResolveIncidentCommand`): the worker gets the job again |
| Ship by hand (`SHIP_MANUALLY`) | The order is at "Ship order" (failing or not) | **Process instance modification** (`newModifyProcessInstanceCommand`): terminates "Ship order", which also clears its incident, and activates "Wait for delivery confirmation" with a `MANUAL-...` tracking number. The app records the shipment and commits the stock, as the worker would have |
| Re-run AI risk review (`RERUN_AI_REVIEW`) | The order waits for approval and nobody decided a round yet | Modification: terminates the approval (its multi-instance body, so all rounds) and activates "AI risk review", which then opens the approval again |
| Move to the newest version (`MOVE_TO_LATEST`) | The order runs on an older version of order-process | **Process instance migration** (`newMigrateProcessInstanceCommand`) to the newest version |

Every deployment of a changed BPMN is a new **version**; running instances stay on the version they started on. The **Ops** tab (`GET /ops/processes`) lists, for each of the app's processes, the versions that still have running instances, and moves them to the newest version in batches of 25 (`POST /ops/migrations`).

How migration works here:

1. The app reads the BPMN of both versions and maps every flow node that kept its **id and type** to itself. Elements whose type changed (in version 1 the approval was a single user task, later a multi-instance) or that were removed are not mapped.
2. Each instance is migrated on its own. Camunda checks the plan against where that instance is: if an active element has no mapping or would change type, it refuses and nothing changes. The app reports how many moved and groups the refusals by Camunda's reason, e.g. "No mapping instruction defined for active element with id 'Task_ShipOrder'".
3. A migration only moves the instance itself: a call activity's child (the shipping instance) stays on its own version.

Every repair and migration goes to the **operator log** (`GET /ops/log`, and the Repair box shows an order's own entries): what was done, to which instance, by whom (the logged-in user) and when. The search API lags a moment behind the engine, so the app remembers instances it just migrated and doesn't offer to move them again.

### What changed between versions

Each row of **Process versions** has **What changed** (`GET /ops/processes/{processId}/changes?from=&to=`): the newest version against the one before, or an older version against the newest, the one its instances would move to. Any two versions can be picked.

- **Elements** added, removed and changed, compared by id. A change lists each field before and after: name, type, the sub-process it sits in, and the Camunda settings: job type and retries, each input and output mapping, headers, called process, decision, form, assignment, due date, priority, timer, message and correlation key, signal, error, multi-instance, listeners, connector properties. The settings come from the BPMN XML of each version (`newProcessDefinitionGetXmlRequest`, `process/BpmnModel.java`).
- **Sequence flows** added, removed and re-routed or with another condition (renaming an element doesn't count as re-routing its flows).
- **What it means for the running instances** of the older version, from the element statistics of that version (`newProcessDefinitionElementStatisticsRequest`: how many instances are active at each element). The app migrates by element id ("Move to vN"), so instances waiting at an element that is gone, or that changed its type, can't be moved: they are listed with the reason. Instances at an element whose settings changed can move and then run with the new settings (a new timer duration, a new job type).
- **Same BPMN**: Camunda gives every resource of a deployment a new version when one file of the deployment changed. The app deploys all its BPMN, DMN and form files together, so many versions are byte for byte the same as the one before; the comparison says so.

### Incidents by cause

**Incidents by cause** in the Ops tab answers "what is broken, and how much of it?" (`GET /ops/incidents`, kept 10 seconds). Operate lists incidents one by one; when a shipping provider is down, that is 50 lines saying the same thing. Here they are one line:

- Every open incident of every process is read (`newIncidentSearchRequest`, state `ACTIVE`, 1,000 at a time with the `after` cursor, up to 10,000).
- Incidents with the same **cause** make one group: the same process, step and Camunda error type (`JOB_NO_RETRIES`, `IO_MAPPING_ERROR`, `UNHANDLED_ERROR_EVENT`...), and the same message once the parts that differ per instance are taken out. Only the first line counts (a worker's stack trace starts on the second), and ids like `ORD-0A9B03E7`, UUIDs and numbers of 4 digits or more become `<id>` and `<n>`. "No stock for ORD-1A2B3C4D" and "No stock for ORD-9F8E7D6C" are one cause; "HTTP 503" and "HTTP 504" stay two.
- Each cause shows how many incidents it has, how many are new in the last 24 hours, since when it happens, the process versions it happens on and the step's name (from each version's BPMN). Opened, it shows what the error type usually means and what to do, the latest message in full with its incident and job key, and the 20 instances it has stopped the longest, each with the order, return or support case it is about (the instance's `orderId`, `returnId`, `caseId` variable).
- When orders of this app are among them, **Retry the incidents of N orders** hands them to the bulk retry below (`POST /ops/bulk` with `RETRY_INCIDENTS`): one batch operation for exactly those orders' instances, the oldest 50 at a time. Fix the cause first: a job retried while the provider is still down fails again.

### Bulk actions (batch operations)

For many orders at once, the **Ops** tab lists running orders **with an incident** (in the order or its shipping instance) or **on an older version** (`GET /ops/bulk/candidates`). Tick the ones you want and pick an action (`POST /ops/bulk`, up to 50 orders):

| Action | What the app sends to Camunda |
|---|---|
| Retry incidents (`RETRY_INCIDENTS`) | Turns a simulated shipping outage off on each shipping instance, then **one batch operation** that resolves the incidents (`newCreateBatchOperationCommand().resolveIncident()`). Camunda gives the failed jobs their retries back itself |
| Move to newest version (`MOVE_TO_LATEST`) | **One migration batch per source version** (`migrateProcessInstance()` with the mapping instructions for the elements both versions share), for the order instance and its running children |

- Every batch is filtered by the **exact list of instance keys** that were picked (`processInstanceKey in [...]`), never by a broad query, so it can't touch anything else.
- Only instances that need it are included: Camunda flags a parent as "has incident" when only its child has one, so the app checks which instance owns the incident. Orders with nothing to do are listed as skipped, with the reason (no open incident, already on the newest version, not running, unknown).
- Batch operations run in the background. The list under the table follows each one (`GET /ops/bulk`, every 2 seconds while one is running): Camunda's state, a progress bar and each instance's result, with Camunda's error for an instance that failed (for example a migration it refuses). The search data can say a batch finished before its items arrive, so the app shows it as running until they do.
- Each batch is kept in the `bulk_actions` table, and every order it touched gets an entry in the operator log.

### Find instances

**Find instances** in the Ops tab answers "which instances have this customer's e-mail, this tracking number, this SKU?" across all processes, running and finished (`GET /ops/find?name=customerEmail&value=anna@example.com`), the way Operate's variable filter does:

- Variable values are stored as JSON, so **is** compares the JSON: `40` finds the number 40 (also stored as `40.0`), `"40"` the text, and anything else is searched as text (`anna@example.com` becomes `"anna@example.com"`). **Contains** uses the search's `like` with `*` around the text; a `*` or `?` you type is meant literally. Upper and lower case count.
- **With a variable name**, the process instance search filters by the variable itself (`ProcessInstanceFilter.variables(...)`): the state and process filters apply first, the total is exact, and the newest instances are shown.
- **Without a name**, every variable is searched (`newVariableSearchRequest` with only a value filter), then the instances of the first 500 variables found. When more variables match, the result says so: give a name to narrow it down.
- Each instance shows its process and version, state, incident, whether another instance called it (shipping-process), the matching variables (and whether they live in a sub-scope), and what it's about: the order, return or support case, read from the instance's (or its parent's) `orderId`, `returnId`, `caseId` variable, with a link to it.

### Alerts

The app reads six values every 30 seconds (`app.alerts.every`) and raises an alert while one is **above its limit**: open incidents, approvals past their due date, orders in progress, orders that didn't complete in the last hour, products at or below their reorder level, and Camunda not answering. The Ops tab shows how many alerts are new; **Mark as seen** takes one off that number, but it stays in the list until the value comes back.

- There is one alert per rule at a time, with the highest value it reached. **Limits** changes a limit or turns a rule off, which counts at once and is remembered in the database.
- A value that can't be read changes nothing: with Camunda away, an incident alert neither ends nor starts, and "Camunda doesn't answer" is raised instead.
- The check is a plain `@Scheduled` method, not a BPMN timer. It isn't part of any process, and it has to work when Camunda doesn't. Alerts are shown in the dashboard only, the app sends no e-mail.

## Timeline

The order details have a **Timeline**: the history Operate shows for an instance, in the dashboard and through the API (`GET /orders/{id}/timeline`, also for returns and support cases).

- It reads every **element instance** of the order's process instance and of the instances it called (`newElementInstanceSearchRequest` per instance, children through `parentProcessInstanceKey`), sorted by start time. Flows, gateways and Camunda's wrappers are left out.
- Each step has its state (running, done, stopped), its start, its end and its **duration**; a running step counts until now. Waits are steps too: the time at "Wait for delivery confirmation" or "Approve order" is how long the order waited for the customer or an approver.
- **Incidents** (`newIncidentSearchRequest`, any state) are shown at the step they happened at, open or resolved. An order whose shipping failed and was retried shows "Ship order" done, with the resolved "Shipping provider unavailable" incident.
- **Longest**: the three steps that took longest. Sub-processes and call activities are left out, since their time is the time of the steps inside them.
- Event sub-processes that ran (a recall check, a late-delivery escalation) appear where they happened.

### Compare two orders

**Compare with another order** in an order's details (`GET /orders/{id}/compare/{other}`) puts the two histories next to each other: what differs in the orders (status, tier, amount, discount...), the first step that only one of them went through, the steps with the largest time difference, and every step with both times.

- Steps are matched by process, element id and how often the step ran, so "Reserve stock" of a back-ordered order has a second row. The shipping instances are included.
- Two orders can run on different versions of the process. The versions are in the head of the table; a step that was added later then shows as "not run".

### Delivery forecast

The details of a running order say when it will probably be delivered (`GET /orders/{id}/forecast`). The app finds the step the order is at, reads the latest 500 orders that left that step in the last 30 days, and looks at what became of them: how many were delivered, and how long that took from the moment they entered the step. "Likely" is the middle of those times, and nine in ten orders were delivered by the second one.

- Only orders that stayed at the step **at least as long as this one already has** count. The forecast therefore moves on while an order waits, and never names a time that has passed for good.
- With fewer than five such orders there is no forecast, and the answer says why.
- It knows nothing about the order itself. A task nobody looks at, or an incident nobody repairs, takes as long as it takes.

## Customer messages (outbox)

Camunda hands a job to a worker **at least once**. When the worker takes longer than the job's timeout, or completing the job fails (the app restarts, the connection drops), Camunda hands the same job out again. A worker that sends an e-mail would then send it twice.

All "Notify customer" / "Tell customer" workers (orders, returns, subscriptions, support cases) hand their message to the **outbox** (`notifications/Outbox.java`) instead of sending it themselves:

- Each message is stored with the **job key** (unique), the job type, the element, the process instance, the recipient, the template and the text.
- When a job comes again, the outbox finds its message by the job key, counts the repeat ("came 2×, sent once") and sends nothing. If two deliveries of the job race, the unique key fails the second one; its job fails and comes again, and then the message is found.
- In a real app the outbox would hand the message to the e-mail service at this point, with the job key as idempotency key; here it logs it (`[outbox] to=… template=… text="…"`).

The order details show **Customer messages** (what the customer was told about this order, with the job that sent it), and the **Ops** tab lists the latest messages of all kinds, filterable by template, with how many repeated jobs were not sent again.

## Path on the diagram

The order details have a **Path on the diagram** box (`GET /orders/{id}/path`, also for returns and support cases): the order's way through its process, drawn on the BPMN of the **version the order runs on** (`GET /ops/diagrams/{processDefinitionKey}`, `newProcessDefinitionGetXmlRequest`; the newest version may look different). The dashboard draws it itself, like the heatmap:

- **Elements** from the instance's element instances (`newElementInstanceSearchRequest`): green when completed, orange where the order is now, red with an open incident, dashed when terminated (for example a reminder timer that stopped when the approval was decided). ×2 and more: reached several times, such as each item's reservation or a step after a back-order loop. Elements the order never reached are faded.
- **Sequence flows taken**, green, from `newProcessInstanceSequenceFlowsRequest` (`GET /v2/process-instances/{key}/sequence-flows`). Flows the order didn't take are faded, so which way each gateway went is easy to see.
- Buttons switch to the **shipping instance** the call activity started (`?instance=` its key; only instances of this order are allowed). "Actual size" shows the diagram unscaled and scrolls to where the order is.

## Task inbox

People work on five kinds of user tasks: **Approve order** (groups `approvers`, later `managers`), **Inspect returned item** and **Call the customer** (group `support`), and, in a stock count, **Count the shelf** (`warehouse`) and **Approve the corrections** (`managers`). Tasklist shows them all; the dashboard's **Tasks** tab does the same for this app, with each task's order, return or case one click away:

- **Views:** all, unassigned, mine ("You are" at the top, remembered by the browser) and overdue, and a filter by candidate group. Highest priority first, then the oldest (`GET /tasks`).
- **Claim** a task before you work on it, **take over** someone else's (only with `override`, otherwise 409), **assign** it to a colleague or **unassign** it (`POST`/`DELETE /tasks/{key}/assignment`: `newAssignUserTaskCommand`, `newUnassignUserTaskCommand`).
- **Priority** (Low 25, Normal 50, High 75, Urgent 90, or any 0-100) and **due date** (`PATCH /tasks/{key}`: `newUpdateUserTaskCommand`; "+1 day" moves it a day later). Tasklist shows the same values. Escalated approvals start at 90, the others at 50.
- **Completing** stays where the data is (the order's approval box, the return's inspection, the case's call back), so each kind keeps its own checks. The approval's four-eyes rule still looks at the assignee when the task completes.

Camunda's search data lags a few seconds behind the engine. Right after a claim, a search still shows the task as free, so another claim would quietly win without "take over". The inbox therefore remembers its own changes of the last 30 seconds and lays them over the search data. Only open tasks of this app's processes can be changed (409 for a completed or cancelled task, 404 for others).

### Job workers

Every service task, task listener, execution listener and connector in the app's processes hands its work to a **job worker** as a job. The **Ops** tab lists every job type with what its jobs are doing (`GET /ops/jobs`):

| Column | Where it comes from |
|---|---|
| Job type, used in | The app's BPMN files: `zeebe:taskDefinition`, `zeebe:taskListener` and `zeebe:executionListener` types, with the processes that use them. Connectors (`io.camunda:...`) are marked |
| Working | Jobs a worker has activated and is working on (state `CREATED` with a worker and a deadline still ahead), plus jobs waiting for a worker |
| Retrying | `FAILED` jobs with retries left: the worker will get them again (after the backoff) |
| Out of retries | `FAILED` jobs with 0 retries: each is an open incident, listed below the table with its order (through the shipping instance's parent for "ship-order"). Repair the order to go on |
| BPMN errors | `ERROR_THROWN` jobs and their most common error code. These are outcomes the process catches on purpose, such as `CARD_DECLINED` or `AI_UNAVAILABLE`, not failures |
| Done, last done | The count of `COMPLETED` jobs, and when and by which worker the newest one was done |

The health column sums it up: Incidents, Retrying, Not picked up (jobs exist, but none was ever done) or OK. Click a job type for its latest jobs in any state, with the step, order, worker, retries and error (`GET /ops/jobs/{type}`). Everything comes from Camunda's job search (`newJobSearchRequest`): one search for the open and failed jobs, one for the BPMN errors and one count per job type, at most once every 5 seconds.

### Messages

A process instance that reaches a message catch event or a receive task opens a **message subscription**: it waits for that message name with the correlation key it computed from its variables (`=orderId` gives `ORD-…`). An event sub-process with a message start event listens the whole time its instance runs. The **Ops** tab lists every message of the app's processes (`GET /ops/messages`):

- the elements that receive it (catch event, receive task, event sub-process, or a start event that creates new instances) and the correlation key expression, read from the BPMN files
- how many instances wait for it now (`newMessageSubscriptionSearchRequest`, state `CREATED`), how many messages it received and when the last one came (`newCorrelatedMessageSubscriptionSearchRequest`), and the latest messages received across all processes

The order details have a **Messages** box (`GET /orders/{id}/messages`, also for returns): what the order and its shipping instance wait for, with the key, what they can receive at any time, and the messages they already got.

**Send a message** (`POST /ops/messages/correlate`) **correlates** a message (`newCorrelateMessageCommand`). Publishing, which the app does elsewhere, hands the message to Camunda with a time to live and returns before anybody got it. Correlating returns the process instance that received it, or 404 when no instance waits for this name and key, and keeps nothing for later. Messages that only start instances (`LowStock`, `StockReportRequested`) are refused. Each message sent goes to the operator log.

One thing the search gets wrong in Camunda 8.8: it keeps **one subscription per element instance**. Both event sub-processes of an order (`CancelOrder` and `AddressChangeRequested`) listen on the process instance itself, so the search lists only one of the two, and sometimes leaves out the one that received the message. The app therefore takes the event sub-process listeners from the BPMN: every running instance has them, with the key read from the instance's variable (`newVariableSearchRequest`), and their "waiting now" count is the number of running instances.

### Process variables

The order details have a **Variables** box (`GET /orders/{id}/variables`): every variable of the order's instance and of the shipping instance it called, from Camunda's variable search (`newVariableSearchRequest`), grouped by the **scope** it lives in:

- the process instance itself, where most variables are
- steps with variables of their own: each multi-instance iteration of "Reserve stock" has its `item` and `reservation`, the fraud checks sub-process its check results, the REST connector its request (`url`, `method`, ...). These stay after the step ended, read-only
- the shipping instance, which got a copy of the order's variables when the call activity started it. Changing the order's variable later doesn't change that copy

The search cuts long values short; "show all" reads the whole value (`GET /orders/{id}/variables/{variableKey}`, `newVariableGetRequest`).

A variable of a scope that still runs can be **changed** (`PUT /orders/{id}/variables` with `scopeKey`, `name` and the new value as JSON text), for example to fix bad data before retrying an incident. The app sends `newSetVariablesCommand(scopeKey)` with `local(true)`, so the value is set in exactly that scope and not passed up to a parent that has a variable of the same name. Only variables that exist can be changed. `orderId`, `returnId`, `caseId`, `subscriptionId` and `loopCounter` stay read-only: the app's database and the message subscriptions (`=orderId`) rely on them, and changing one would cut the instance off. Every change goes to the operator log with the old and the new value. The search shows the new value a moment later, so the app shows what it set for 30 seconds.

### Move an order to another step

The order details have a **Move to another step** box for repairs the fixed buttons don't cover, such as running "Ship order" again after the carrier lost the parcel, or skipping a step that can't succeed. It's process instance modification, as in Operate:

1. Pick the instance: the order's `order-process` instance or an instance it called (shipping, an approval).
2. Tick the steps to end (the active element instances; plain steps are ticked, sub-processes and multi-instance bodies not) and pick the step to start.
3. Optionally give variables as a JSON object; they are set in the instance's own scope, so the rest of the process sees them.

The app sends one `newModifyProcessInstanceCommand(key).activateElement(target).withVariables(vars, processId).and().terminateElement(k)...`, and Camunda applies all of it or nothing. Before sending, the app checks the target against that version's BPMN: start events, boundary events, and steps inside a multi-instance or event sub-process can't be started (Camunda can't pick an iteration or the triggering event), and only element instances that are active in that instance can be ended. `orderId` and the other ids stay read-only, as in the variables box. Ending a call activity ends the instance it called. Every move goes to the operator log (`MOVE_TOKEN`) with the steps ended and started.

### Waiting longer than usual

**Waiting longer than usual** in the Ops tab lists the instances waiting in a step much longer than that step usually takes (`GET /ops/slow-steps?factor=2`, kept 15 seconds). It answers "what is stuck?" without a fixed limit per step: a payment call that hangs for 2 minutes is stuck, a parcel that waits 2 days for delivery may not be.

- **Usually** is the step's own history: the 90th percentile of how long the step took in the instances that completed it in the last 30 days (the newest 500 completed element instances of that element, from the element instance search). A step with fewer than 5 completed runs has no baseline and is only counted.
- A wait counts when it is longer than **factor × the usual time** (1.5 to 10, default 2) and at least a minute, so very quick steps don't flag every short hiccup.
- Per step: how many instances are in it, how many are over the limit, the median and 90th percentile, the limit, the oldest wait, and how many have an incident. Below, the 50 waits furthest over, with the order, return or case they belong to (an order links to its details; one from an earlier database says so).
- The steps looked at are the ones where an instance spends time: service, user, receive, send and business rule tasks, and intermediate catch events (up to 10,000 active of each type).
- The baseline is only as good as the history: if most deliveries in your history were confirmed within seconds (the E2E script does that), every real parcel waiting a day counts as slow.

### Timers

**Timers** in the Ops tab lists the timers waiting in running instances and when each fires (`GET /ops/timers`, kept 10 seconds); the order details have a **Timers** box for the order's instances (`GET /orders/{id}/timers`). Camunda has no timer search, so the app works them out the way Camunda creates them:

| Timer | Waits on | Fires |
|---|---|---|
| Timer catch event (`Waited too long`, `Wait for supplier delivery`, `Next delivery date`) | The event itself, active while the instance waits there | `timeDate`: at that date; `timeDuration`: that long after the event became active |
| Boundary timer (`10 minutes` on "Wait for delivery confirmation", `Not decided in time` and `Remind (up to 3x)` on "Approve order") | The activity it is attached to (for a multi-instance activity, its body) | From when the activity became active; a cycle like `R3/PT2M` every 2 minutes, 3 times |
| Timer start event (`Every 5 minutes` of stock-report) | Nothing: it starts instances | One period after the newest instance started |

- The expression is evaluated with the instance's variables: a literal (`PT10M`), a variable (`=approvalEscalateAfter`) or texts and variables joined with `+` (`="R3/" + approvalRemindEvery`). Anything more complex shows "can't tell". Camunda evaluates it once, when the timer is created, so changing the variable later doesn't move the timer.
- **Waiting**: due in the future. **Fired**: a non-interrupting timer that already fired; the activity goes on (the delivery reminder of most parcels). **All fired**: a cycle that used all its repetitions. **Late**: due more than 30 seconds ago and the element is still waiting, which points at a busy or stopped engine.
- The element instances come from the element instance search (state `ACTIVE`, per process and element, up to 1,000 each); the timer definitions from each version's BPMN.

### Cluster

At the bottom of the **Ops** tab, **Cluster** shows what the app runs against (`GET /ops/cluster`, kept 5 seconds):

- **Status** (`newStatusRequest`: UP when at least one partition has a healthy leader) and how long Camunda took to answer.
- **Topology** (`newTopologyRequest`): the brokers with their address and version, and the **partitions**. Process instances live on partitions; each partition has one **leader** broker that processes its commands, and with replication, followers with copies. The table shows each partition's replicas with role and health.
- **Usage** (`newUsageMetricsRequest`): process instances started, decision instances evaluated and distinct task assignees, today and over the last 7 and 30 days. These are the numbers Camunda licenses are counted by; Camunda updates them every few minutes, so the latest instances may not be in them yet.
- **How the app connects**: the client version, REST and gRPC address, and the job worker settings (threads, jobs at once, job timeout, poll interval, streaming).

Warnings point out what needs attention: a partition without a leader, an unhealthy replica, a broker that doesn't answer, brokers on different versions (a rolling update), or a client on another minor version than the cluster. On Camunda 8 Run (one broker, one partition, replication factor 1) only an info about replication shows. When Camunda doesn't answer at all, the panel says so instead of failing.

### Approvals report

Below the task inbox, **Approvals** (`GET /ops/approvals`) shows the decisions of the last 24 hours, 7 or 30 days: how many orders were approved and rejected, how long a decision took (typical and nine in ten), how many came after the due date or after the hand-over to the managers, and the same per approver.

- The times are those of Camunda's user task (created to completed), also for tasks completed in Tasklist. The approver is the task's assignee; below the four-eyes amount a decision needs no name, and those are counted together.
- A process instance keeps one value of `approved`, that of the last round. An earlier round of a four-eyes approval must have been a yes, because a no ends the rounds.
- Tasks that ended without a decision (the customer cancelled, a recall) are counted separately, not as rejections.

## Decision insights

The **Decisions** tab shows how the app's DMN decisions are used (`GET /ops/decisions`): every decision's newest version, how often Camunda evaluated it, how many evaluations failed and when it last ran (counts from `newDecisionInstanceSearchRequest`).

Pick a decision (`GET /ops/decisions/{id}?sample=200`) to see its newest **table** (read from the DRD XML: inputs, outputs, every rule), with how often each rule **matched** in the latest 50 to 300 evaluations:

- **Never matched** marks a rule nobody reached in the sample. In the shipping table, the EU and world rows stay at 0 while all orders go to Germany. A FIRST table can also hide a rule behind an earlier one that always wins.
- **No rule matched**: in a FIRST or UNIQUE table the result was null, which points to a gap. In a COLLECT table (`order-promotions`) it just means no promotion applied.
- **Results**: the outputs the decision gave, most frequent first, and **failed evaluations** with Camunda's message.
- The sample can span several versions (after an edit of the rates, for example). Rules the newest version no longer has are listed apart.

The decision instance search doesn't return the matched rules, so the app gets the latest evaluations one by one (`newDecisionInstanceGetRequest`, in parallel) and keeps the result for 30 seconds. That's why the sample is limited to 300.

### Try a decision

Under the table of a decision, **Try it** evaluates it with values you type, without starting a process (`POST /ops/decisions/{decisionId}/try`, `newEvaluateDecisionCommand` in `process/DecisionTrial.java`):

- **The form knows what the decision needs.** The app reads the variables from the DMN: the ones its input expressions use, and those of the decisions it requires, without the results these hand over. "Carrier and cost" reads `shippingZone` and `parcelSize`, but what it needs from you is `shippingCountry`, `items` and `expressShipping`.
- **It starts with real values**: the variables of the process instance that evaluated the decision last, or of an order you name (its own instance or its shipping instance). Change one and see what would have happened.
- **Any version, or two at once**: "compared with" evaluates a second version with the same values and says whether both decide the same. Use it after changing the shipping rates: what would this order have cost before?
- The result shows every decision of the graph with its inputs and the rules that matched, and marks the newest version's matched rules in the table above.

A trial changes nothing in the app, but Camunda records it like any evaluation, so it counts in the statistics above.

## Process heatmap

The **Heatmap** tab answers "where are my orders, and where do they get stuck?" for each of the app's processes:

- The **diagram** is the newest version's BPMN, drawn by the dashboard itself from the diagram interchange in the XML (the positions the modeler saved: `BPMNShape` bounds and `BPMNEdge` waypoints). The darker a step, the more instances are there; an orange badge says how many, a red badge how many have an incident.
- The **numbers** come from Camunda's process definition statistics (`POST /v2/process-definitions/{key}/statistics/element-instances`, `newProcessDefinitionElementStatisticsRequest` in Java). That call works per version, so the app asks once per deployed version and adds them up by element id. Steps that only older versions have (for example `Task_ShipOrder` from before shipping moved into its own process) are listed under the diagram as "older versions only".
- Three windows: **Running now** (only running instances: where they are), **Last 24 hours** (instances started since then, finished or not: where they went) and **All time**.
- Click a step to see **who waits there longest**: an element instance search for that step, sorted by start date. For order-process and shipping-process each entry leads to its order (the shipping child finds it through its parent instance).

Two things to know about the statistics: an element that has an incident is counted under `incidents`, not under `active`, so "here" is active + incidents; and steps can't be added up to the number of instances (a sub-process and the task inside it both count), so the instance totals come from a process instance search. Like all search data, the counts lag a moment behind the engine. The tab refreshes every 15 seconds while it's open.

### Deployed resources

**Deployed resources** in the Ops tab (`GET /ops/resources`) lists every process, decision model and form in Camunda with all its versions.

- **Newest version** says whether what new instances use is still the file this app ships. *Changed after* means that the app's file is an older version and something else was deployed on top of it, from the Modeler or with the shipping rates editor. The app deploys its own files again when it starts, so a restart puts the app's version back on top: take the change into `src/main/resources/camunda` if you want to keep it. The latest 25 versions are compared; line ends don't count.
- **Uses / used by** comes from the newest versions: the processes they call, the decisions they evaluate and the forms they show. Ids that are FEEL expressions are only known when a process runs, so they are not listed.
- **View** and **Download** return any version as the file it was deployed as, for example to open an old version in the Modeler.
- Camunda 8.8 has no search for forms. They are found through the latest 100 user tasks of each step that shows one, so a form that no task has used yet has no versions here.

### Started and finished

Two charts under the heatmap show whether the process keeps up (`GET /ops/throughput/{processId}`): how many instances started and ended (completed or cancelled) in each hour of the last 24, or each day of the last 7 or 30, and how many were in progress at the end of each. Point at an hour or day, or use the arrow keys, for its numbers; a table below the charts has all of them.

- **No instance is read**: each bar is the total of a process instance search (`startDate` or `endDate` in a range, page size 1), so the numbers are exact however many instances there are.
- **What was in progress** isn't stored anywhere. The app starts with what is in progress now and goes back bucket by bucket: without the instances that started in it, with those that ended in it.
- Days are those of your browser's time zone; a day is 23 or 25 hours long when the clocks change. The last bar is the current hour or day, so far.

### How long it takes (cycle times)

Under the heatmap, **How long it takes** answers "how long do orders take, and where does the time go?" for the process picked above (`GET /ops/cycle-times/{processId}?window=DAY|WEEK|MONTH&targetMinutes=15`):

- **Completed instances** of the window (`newProcessInstanceSearchRequest`, state `COMPLETED`, `endDate` from the window's start): the median, p90, p95, longest and average from start to end, and a distribution from "≤ 10 s" to "> 1 day". With a **target**, the share that finished within it.
- **By outcome**: the end event each instance finished at, with its count and times, such as "Order completed" against "Order cancelled (no stock)". An instance passes several end events (its sub-processes', an event sub-process's "Not affected"), so the outcome is the end event that ended together with the instance.
- **The slowest** completed instances and the **running** ones that have run longest, and how many running instances are already older than the window's p90.
- **Where the time goes**: tasks and waits (service, user, receive, send, business rule tasks, catch events) measured on their own element instances, by total time, with count, p50, p90 and longest. A slow job worker, a long approval or a parcel that waits for its confirmation shows here. A step can also take long because no worker was running (while the app restarts, for example): the job waits until one picks it up.

Up to 5,000 of the latest completed instances are measured (all are counted); steps and outcomes are read for the same period, up to 10,000 step instances per type. The result is kept for 15 seconds.

### Handbook

**Handbook** at the bottom of the Heatmap tab tells the process in words: each step in the order of the flow, which job, connector, person or decision does it, what can interrupt it (timers, errors, escalations), where each choice leads and under which condition, and how a step is undone. **Download** gives it as Markdown, for one process (`GET /ops/handbook/{processId}.md`) or all of them (`GET /ops/handbook.md`).

- It is worked out from the BPMN of the newest version in Camunda, also when somebody deployed that from the Modeler. Nobody has to keep it up to date.
- What a modeler writes into an element's **documentation** is quoted with the step, so that is the place for the *why*; the rest of the text is only what the model says.
- A step comes after everything that leads to it. Where the flow jumps back or ahead, the step says **Goes on with**.

## Shipping carrier and cost

Shipping-process starts with **Choose carrier**, a business rule task that calls `shipping-carrier`. That decision is the top of a small **decision requirements graph** (DRD, in `shipping-carrier.dmn`): it needs two other decisions, and Camunda evaluates those first and hands their results in under their decision ids.

| Decision | Hit policy | In | Out |
|---|---|---|---|
| `parcelSize` | UNIQUE | units in the order (`sum(items.quantity)`) | `SMALL` (up to 2), `MEDIUM` (3-5), `LARGE` (more) |
| `shippingZone` | FIRST | `shippingCountry` (default `DE`) | `DOMESTIC` (Germany), `EU`, `WORLD` |
| `shipping-carrier` | FIRST | `shippingZone`, `parcelSize`, `expressShipping` | `{carrier, service, cost, days}` |

For example: Germany, small parcel → DPD Classic, 4.50 EUR, 2 days; 7 units to the Netherlands → DHL Europaket, 19.90 EUR; express to Austria → UPS Express Saver, 29.90 EUR; anything outside Europe → UPS Standard or Worldwide Express. Open the DMN file in Camunda Modeler to see the graph and change the rules.

- The order gets `shippingCountry` (two letters, default `DE`) and `expressShipping` from `POST /orders` or the new-order form, which shows a live **shipping quote** as you pick country, express and items.
- The task's `resultVariable` is `shipping`. **Ship order** reads it and records carrier, service, cost and delivery days on the order (`shipping` in `GET /orders/{id}`).
- **Why this carrier** in the order's detail shows each decision Camunda evaluated, with its inputs and the rule that matched. It comes from the decision instance search for the order's shipping instance (`newDecisionInstanceSearchRequest`, then `newDecisionInstanceGetRequest` for each, since the search leaves out inputs and rules). Operate's **Decisions** view shows the same.
- `POST /shipping/quote` evaluates the graph without a process (`newEvaluateDecisionCommand`). The response lists every decision it evaluated, the required ones first.

Shipping instances that started before this task was added stay on their version and ship without a carrier choice.

### Changing the rates

The **Ops** tab has the carrier table's rows as a form: carrier, service, cost and delivery days of each row can be changed (`GET`/`PUT /shipping/rates`). The conditions (zone, parcel size, express) stay as they are; change those in Camunda Modeler.

- **Deploy** changes the newest DMN's XML and deploys it as a **new version** (`newDeployResourceCommand().addResourceStringUtf8(xml, "shipping-carrier.dmn")`). Camunda versions the whole graph: `parcelSize` and `shippingZone` get a new version too.
- From then on every carrier choice and quote uses the new version: the business rule task's `calledDecision` asks for the latest one. Orders that already chose a carrier keep their cost; Camunda never changes a finished decision.
- The change says which version it was made on (`baseVersion`). If someone deployed another version since, it fails with 409 instead of quietly undoing their change.
- **Versions** lists the decision's versions (`newDecisionDefinitionSearchRequest`), with who changed what and why for those deployed from the editor (table `rate_changes`). **Deploy again** takes an earlier version's XML (`newDecisionRequirementsGetXmlRequest`) and deploys it as the newest version, since Camunda has no "roll back".
- **Download DMN** gives the newest XML, to open in Camunda Modeler or to put into `src/main/resources/camunda`.

At start-up the app deploys the DMN file of the project (`@Deployment`). Camunda skips a resource that is the same as its newest version, but an edited version is different. So after a restart the file's rates are the newest version again. To keep a change, download the DMN and replace the file.

## Subscriptions

A subscription is a **long-running process instance**: one **subscription-process** instance lives for as long as the subscription does, possibly months. It shows timers, loops and messages to a waiting instance.

Subscribing (`POST /subscriptions`, or **New subscription** in the dashboard) saves the subscription and starts its instance. Every cycle:

1. **Prepare order:** picks this cycle's order id, `SUB-xxxxxxxx-1`, `-2` and so on (a retried job gets the same id).
2. **Place order:** a **call activity** starts a normal **order-process** instance with the subscription's customer, items, amount and payment method. The subscription waits until that order ends, whichever way: stock, pricing, approval for large orders, payment, shipping and delivery all work as for any other order. Confirm the delivery in the Orders view.
3. **Record order result, plan next:** counts the order (delivered or not) and works out the next order date on the original schedule (start + n × interval). If an order took longer than the interval, the missed dates are skipped, not placed all at once.
4. **Continue?** After the last order (`deliveries`, if set) the subscription is Completed. After **two failed orders in a row** (card declined, out of stock, rejected...) it's Stopped and the customer is told. Otherwise:
5. **Wait** (event-based gateway) for whichever comes first: the **timer** (its date comes from the `nextDeliveryAt` variable), or a customer request:
   - **Skip:** the next order moves one interval later.
   - **Pause:** no timer waits while paused. **Resume** plans the next order one interval from now.
   - **Cancel:** the customer is told and the instance ends.

The first order is placed right away. Requests are messages correlated by `subscriptionId`. The API accepts one at a time (409 while an earlier one is still being handled, or if it doesn't fit the status: resume an active subscription, skip a paused one). A request sent while an order is running is buffered (the message has a time to live) and handled when that order ends; a cancel lets the running order finish. Intervals are ISO-8601 durations from 30 seconds (`PT30S`) to 366 days (`P366D`); the API shows them as Java durations (a week is `PT168H`). Statuses: Active, Paused, Completed, Cancelled, Stopped.

## REST API

| Method and path | What it does | Responses |
|---|---|---|
| `POST /orders` | Validates the order (optional `shippingCountry`, two letters, and `expressShipping`), saves it, starts `order-process` | 201 (Location header), 400 with field errors (also for a recalled product, on `items`) |
| `GET /orders?limit=20` | Latest orders from the database (limit 1-200) | 200, 400 |
| `GET /orders/stats` | Counts per status, in progress, completed, not completed and revenue over **all** orders (computed by the database) | 200 |
| `GET /orders/export.csv?status=all&q=&from=&to=&zone=UTC` | Orders as a CSV file, newest first. `status`: all, running, completed, failed, backorder; `q`: part of the id, e-mail, source or status; `from`/`to`: days (yyyy-MM-dd, both included) in `zone`. `GET /orders/export/count` with the same parameters says how many | 200, 400 |
| `GET /search?q=` | Quick search over ids, numbers, addresses, products, codes and process instance keys (2-100 characters; up to 5 of each kind) | 200, 400 |
| `GET /orders/{id}/notes` | Team notes on an order, newest first | 200, 404 |
| `POST /orders/{id}/notes` | Adds a note. Body: `text` (up to 1000 characters), optional `author` | 201, 400, 404, 409 with 100 notes already |
| `DELETE /orders/{id}/notes/{noteId}` | Deletes a note | 204, 404 |
| `POST /orders/notes/count` | How many notes these orders have (`orderIds`, up to 200; orders without notes are left out) | 200, 400 |
| `GET /orders/{id}/receipt` | The receipt of a paid order: items, discounts, payments, refunds | 200, 404, 409 if it wasn't paid |
| `GET /orders/{id}/receipt.html?zone=UTC` | The same as a page to print | 200, 400, 404, 409 |
| `GET /inventory/demand?days=30&limit=15` | Units shipped, reserved, missed and returned per product for orders of the last `days` (1-365), and how long the stock lasts | 200, 400 |
| `GET /ops/handbook/{processId}` | The newest version of one of the app's processes in words, step by step | 200, 404 |
| `GET /ops/handbook/{processId}.md`, `GET /ops/handbook.md` | One process, or all of them, as a Markdown file | 200, 404 |
| `GET /ops/approvals?days=7` | Approval decisions of the last `days` (1-90): totals, times, per approver, slowest and latest | 200, 400 |
| `GET /ops/alerts`, `GET /ops/alerts/unseen` | Active and earlier alerts with the rules and their values now; how many are new | 200 |
| `PUT /ops/alerts/rules/{rule}` | Set a rule's limit or turn it off: `{"limit": 10, "enabled": true}` | 200, 400 |
| `POST /ops/alerts/{alertId}/seen`, `POST /ops/alerts/check` | Mark an alert as seen; check every rule now | 200, 404 |
| `GET /orders/{id}/compare/{other}` | Two orders side by side: differences, where they part, times per step | 200, 404, 409 for the same order twice |
| `GET /orders/{id}/forecast` | When a running order will probably be delivered, worked out from earlier orders at the same step | 200, 404 |
| `GET /inventory/{sku}/movements?limit=50` | Every change of a product's stock with its reason, the last one first (limit 1-500) | 200, 400, 404 |
| `GET /orders/{id}/again` | A new order filled in from this one, with notes on what is different. Places nothing | 200, 404, 409 if it has no items |
| `GET /orders/{id}/tags` | The tags of an order | 200, 404 |
| `POST /orders/{id}/tags` | Add one: `{"tag": "call back"}`. Answers with all of them | 200, 400, 404, 409 over 10 |
| `DELETE /orders/{id}/tags/{tag}` | Remove one | 204, 404 |
| `GET /order-tags` | Every tag in use, with the number of orders | 200 |
| `GET /order-tags/{tag}/orders?limit=200` | The newest orders with this tag | 200, 400 |
| `POST /orders/tags/find` | The tags of up to 200 orders: `{"orderIds": […]}` | 200, 400 |
| `POST /orders/import/check` | What a CSV file (`text/csv` body) would place, line by line. Places nothing | 200, 400, 413 |
| `POST /orders/import` | Place its orders; the same file again places nothing twice | 200, 400, 413, 422 if a line is wrong, 503 if Camunda stopped answering |
| `GET /reports/sales?days=30&zone=UTC` | Orders and revenue per day and by tier, country, source and customer, with the period before | 200, 400 |
| `GET /reports/returns?days=30&limit=10` | Returns of the orders delivered in this time, by reason and product | 200, 400 |
| `GET /suppliers/scorecard?days=30` | Suppliers compared: answers in time, time to answer, price against the lowest, orders won | 200, 400 |
| `GET /feedback?days=30&limit=20` | Customer feedback: asked, answered, answer rate, stars given, follow-ups, latest answers | 200, 400 |
| `GET /orders/{id}/feedback` | The feedback of an order (`/notifications`: the messages sent about it) | 200, 404 if not asked yet |
| `POST /orders/{id}/feedback` | The customer's answer: `{"rating": 1-5, "comment": "..."}` (publishes `FeedbackGiven`) | 202, 400, 404, 409 rated already or too late |
| `POST /waitlist` | Put a customer on the waitlist of a product that is out of stock: `{"sku": "SKU-3", "email": "sam@example.com", "days": 30}` (1-365, default 30); starts `waitlist-process` | 201, 400, 404, 409 in stock, discontinued or waiting already |
| `GET /waitlist?sku=&status=&limit=50` | How many wait per product, and the latest entries (status `WAITING`, `NOTIFIED`, `EXPIRED`, `LEFT`) | 200, 400 |
| `GET /waitlist/{id}` | One entry (`GET /waitlist/{id}/notifications`: the messages sent) | 200, 404 |
| `DELETE /waitlist/{id}` | The customer leaves the waitlist (publishes `WaitlistLeft`) | 202, 404, 409 if not waiting |
| `GET /ops/model-check?severity=` | The model check of the app's BPMN and DMN files: counts and findings (`ERROR`, `WARNING`, `INFO`) | 200, 400 |
| `GET /fraud/blocklist` | The blocklist, with the configured domains first | 200 |
| `POST /fraud/blocklist` | Add an entry: `{"value": "example.com", "action": "BLOCK", "reason": "chargebacks", "days": 30}` (`FLAG` puts it on watch; no `days`: until removed) | 201, 400, 409 if it is there |
| `DELETE /fraud/blocklist/{id}` | Remove an entry | 204, 404 |
| `GET /ops/digests?limit=5` | The digest schedule and the latest digests: period, figures, what needs attention, the text sent | 200, 400 |
| `GET /ops/digests/{id}` | One digest | 200, 404 |
| `POST /ops/digests` | Sends a digest now (publishes `OpsDigestRequested`) | 202 |
| `POST /stock-counts` | Starts a stock count of `skus` (none: every product that isn't recalled; at most 50) | 201, 400, 404 |
| `GET /stock-counts?limit=5` | The latest counts with their lines: books, counted, difference, stock now | 200, 400 |
| `GET /stock-counts/{id}` | One count | 200, 404 |
| `POST /stock-counts/{id}/lines/{sku}` | What was found on the shelf (`counted`): completes that product's "Count the shelf" task | 200, 400, 404, 409 |
| `POST /stock-counts/{id}/approval` | A manager's decision on big differences (`approved`) | 200, 400, 404, 409 |
| `POST /webhooks` | Sends the app's customer messages to `url` (`events`: templates, none for all). The answer has the signing secret, once | 201, 400, 409 |
| `GET /webhooks` | The webhooks with their deliveries per state (no secrets) | 200 |
| `DELETE /webhooks/{id}` | Stops sending to it | 204, 404 |
| `GET /webhooks/deliveries?endpointId=&limit=30` | The latest deliveries: event, subject, state, attempts, last answer | 200, 400 |
| `GET /webhooks/deliveries/{id}` | One delivery | 200, 404 |
| `POST /webhook-test/{name}?failFirst=0` | **No login**: the built-in test receiver; 503 for the first `failFirst` attempts of a delivery, then 204 | 204, 503 |
| `GET /webhook-test/{name}` | What the test receiver got (in memory, latest 50) | 200 |
| `POST /scheduled-orders` | Places `order` (the body of `POST /orders`) at `placeAt` (10 s to a year ahead) | 201, 400 |
| `GET /scheduled-orders?limit=20` | How many wait, the next ones, and the latest that were placed, refused or cancelled | 200, 400 |
| `GET /scheduled-orders/{id}` | One scheduled order: status, order id once placed, reason when refused | 200, 404 |
| `POST /scheduled-orders/{id}/cancel` | Cancels it before its time (message `ScheduledOrderCancelled`) | 202, 404, 409 |
| `GET /ops/task-times?days=7` | User task wait times of the last `days` (1-90): per kind of task and per person | 200, 400 |
| `GET /activity?q=&user=&failed=false&before=&limit=50` | The change history, newest first: `{"entries": [...], "more"}` | 200, 400 |
| `GET /customers/segments?days=365&members=10` | Customers by recency, frequency and spend: per segment the count, spend, share and the customers who spent the most | 200, 400 |
| `GET /orders/duplicates?days=7&withinMinutes=10` | Orders that look like the same order placed twice: groups by customer and amount, with "same items" | 200, 400 |
| `GET /orders/{id}/tracking-link` | The customer's tracking link: `{"orderId", "token", "path"}` | 200, 404 |
| `GET /track/{id}?t=` | **No login**: the tracking data of the order, if `t` is the right signature | 200, 404 |
| `GET /ops/resources` | What is deployed in Camunda: processes, decision models and forms, with versions, what uses what, and whether the newest version is this app's file | 200 |
| `GET /ops/resources/{type}/{key}` | One version as a file. `type`: PROCESS, DECISION, FORM; `key`: its key in Camunda | 200, 400, 404 |
| `GET /customers?q=&limit=25` | Customers whose e-mail address contains `q`, the latest to order first (limit 1-100) | 200, 400 |
| `GET /customers/one?email=` | One customer: totals, running orders with their step in Camunda, what is open, and a history | 200, 400, 404 |
| `GET /orders/{id}` | The order record plus live process status (active steps, incidents) from Camunda | 200, 404 |
| `POST /orders/{id}/delivery-confirmed` | Publishes the `DeliveryConfirmed` message | 202, 404, 409 if the order already ended |
| `POST /orders/{id}/address` | Body `{"address": "..."}` (max 300 characters): publishes `AddressChangeRequested`, the order applies it unless the parcel already left | 202, 400, 404, 409 if the order ended or the parcel is already with the carrier |
| `POST /orders/{id}/cancel` | Publishes `CancelOrder`: cancels and refunds if already charged | 202, 404, 409 if the order already ended |
| `POST /orders/{id}/approval` | Body `{"approved": true, "comment": "...", "approver": "Anna"}`: completes the "Approve order" user task (`approver` is required from 10,000 EUR, four-eyes rule) | 202, 400, 404, 409 if not waiting for approval or refused by the four-eyes rule |
| `GET /orders/{id}` → `reservations` | Stock lines of the order: SKU, quantity, status and reason | |
| `GET /orders/{id}` → `process.aiReview` | The AI risk review result (recommendation, risk score, reason) once the step ran | |
| `GET /orders/{id}` → `returns`, `returnWindowEndsAt` | The order's returns, and when its return window ends (null unless delivered) | |
| `POST /orders/{id}/returns` | Body `{"reason": "CHANGED_MIND", "comment": "..."}` (reason: `CHANGED_MIND`, `DAMAGED`, `WRONG_ITEM`, `NOT_AS_DESCRIBED`, `OTHER`): starts `return-process` | 201 (Location header), 400, 404, 409 if not delivered, window closed or already returned |
| `GET /returns?limit=20` | Latest returns (limit 1-200) | 200, 400 |
| `GET /returns/{id}` | The return record plus live process status | 200, 404 |
| `POST /returns/{id}/item-received` | The parcel arrived: publishes `ReturnItemReceived` | 202, 404, 409 if not awaiting the item |
| `POST /returns/{id}/inspection` | Body `{"accepted": true, "condition": "AS_NEW", "note": "..."}` (condition: `AS_NEW`, `USED`, `DAMAGED`): completes the inspection user task | 202, 400, 404, 409 if not waiting for inspection |
| `GET /returns/{id}/photos` | The return's photos (also in `GET /returns/{id}` → `photos`): file name, type, size, Camunda document id and `url` | 200, 404 |
| `POST /returns/{id}/photos` | Multipart, field `file`: a JPEG, PNG, GIF or WebP picture, stored in Camunda's document store and added to `damagePhotos` | 201 (Location header), 400 if not a picture, 404, 409 if the return is closed or has 5 photos, 413 over 5 MB |
| `GET /returns/{id}/photos/{photoId}` | The picture | 200, 404, 410 if Camunda no longer has it |
| `DELETE /returns/{id}/photos/{photoId}` | Removes the photo from the store and the return | 204, 404, 409 if the return is closed |
| `POST /promotions/quote` | Body like an order (`amount`, `items`, `customerTier`, `promoCode`): price preview with the applied promotions and the code's status | 200, 400, 502 |
| `GET /promo-codes` | All promo codes with uses and status (Active, Inactive, Expired, Used up) | 200 |
| `GET /promo-codes/{code}` | One promo code | 200, 404 |
| `PUT /promo-codes/{code}` | Body `{"description", "type": "PERCENT" or "FIXED", "value", "minOrderAmount", "validUntil", "maxRedemptions", "active"}`: create or change a code (uses so far are kept) | 200, 400 |
| `GET /inventory` | All products with stock, reserved units, reorder settings and status | 200 |
| `GET /inventory/{sku}` | One product | 200, 404 |
| `PUT /inventory/{sku}` | Body `{"name", "stock", "reorderLevel", "reorderQuantity"}`: create a product or correct it | 200, 400, 409 if recalled and stock or reorder settings change |
| `POST /inventory/{sku}/restock` | Starts restock-process now (`LowStock` message) | 202, 404, 409 if discontinued or recalled |
| `GET /stock-reports` | The schedule (`R/PT5M`), the "not selling" period and the latest 10 stock reports, newest first | 200 |
| `POST /stock-reports` | Runs the stock report now (`StockReportRequested` message, no correlation key) | 202 with the message key |
| `POST /inventory/{sku}/recall` | Body `{"reason": "..."}`: recalls the product and starts `recall-process` | 202 (Location header), 400, 404, 409 if already recalled, 502 |
| `POST /gift-cards` | Body `{"amount": 50, "recipientEmail": "..."}` (1 to 10,000 EUR, email optional): issues a gift card with a new code | 201 (Location header), 400 |
| `GET /quotes?sku=...&limit=30` | Latest requests for quotes (one per restock), newest first, with each supplier's quote, the decision and the purchase order | 200 |
| `GET /quotes/{rfqId}` | One request for quotes | 200, 404 |
| `POST /quotes/{rfqId}/{supplier}` | A supplier's answer: `{"unitPrice": 4.5, "leadTimeSeconds": 30}`. `onTime: false` in the reply if the quotes were already collected (kept, not used) | 200, 400, 404 (unknown request, or supplier not asked), 409 if already answered |
| `GET /gift-cards` | All gift cards, newest first, with balance and bookings (issued, redeemed by an order, restored, return credit) | 200 |
| `GET /gift-cards/{code}` | One gift card (the code isn't case-sensitive) | 200, 404 |
| `GET /recalls` | All recalls, newest first, with stopped orders, quarantined units and notices | 200 |
| `GET /recalls/{id}` | One recall | 200, 404 |
| `POST /subscriptions` | Body `{"customerEmail", "customerTier", "amount", "items", "paymentMethod", "interval": "P7D", "deliveries": 12}` (`deliveries` optional: until cancelled): starts `subscription-process`; the first order is placed right away | 201 (Location header), 400 (also for an interval outside 30 s to 366 days, or a recalled product), 502 |
| `GET /subscriptions` | All subscriptions, newest first, with next order date, counts and the orders placed | 200 |
| `GET /subscriptions/{id}` | One subscription | 200, 404 |
| `POST /subscriptions/{id}/skip`, `/pause`, `/resume`, `/cancel` | Sends the request to the waiting process as a message | 202, 404, 409 if it doesn't fit the status or another request is still pending, 502 |
| `POST /orders/{id}/support-cases` | Body `{"topic": "LATE_DELIVERY", "description": "...", "handler": "PERSON"}` (topic: `DAMAGED_ITEM`, `LATE_DELIVERY`, `WRONG_ITEM`, `BILLING`, `OTHER`; handler: `PERSON`, the default, starts `support-case`, `CLAUDE` starts `support-case-ai`) | 201 (Location header), 400, 404, 409 if the order already has an open case |
| `GET /support-cases?limit=50` | Latest support cases (limit 1-200) | 200, 400 |
| `GET /support-cases/{id}` | The case, its steps, what is still allowed (`refundable`, `giftCardLeft`, `canReplace`, `callOpen`) and the live process status | 200, 404 |
| `POST /support-cases/{id}/steps` | Body `{"kind": "REFUND", "amount": 15}`; kind: `REFUND` and `GIFT_CARD` (with `amount`), `REPLACEMENT` (optional `note`), `CALLBACK`, `CLOSE` (`note` = the resolution): activates that activity in the ad-hoc sub-process | 202, 400, 404, 409 if the case isn't open, Claude handles it, or the rules don't allow the step |
| `POST /support-cases/{id}/call` | Body `{"note": "..."}`: the agent called the customer (completes the "Call the customer" user task) | 202, 400, 404, 409 if no call back is waiting |
| `GET /orders/{id}/repair` | Where the order's instance is (version, newest version, incident), the repairs that fit right now, and the order's operator log | 200, 404 |
| `POST /orders/{id}/repair` | Body `{"action": "RETRY_SHIPPING"}`; action: `RETRY_SHIPPING`, `SHIP_MANUALLY`, `RERUN_AI_REVIEW`, `MOVE_TO_LATEST` | 200 (the log entry), 400, 404, 409 with the reason if the repair doesn't fit or Camunda refused it |
| `GET /ops/processes` | For each process: newest version and the versions that still have running instances | 200 |
| `POST /ops/migrations` | Body `{"processId": "order-process", "fromVersion": 6, "limit": 25}` (limit 1-100): moves up to `limit` running instances of that version to the newest version | 200 (`moved`, `refused` with reasons, `stillRunning`), 400, 409 if the version is the newest or the process unknown |
| `GET /ops/log?limit=30` | The latest repairs and migrations (limit 1-200) | 200, 400 |
| `GET /ops/bulk/candidates?kind=INCIDENT` | Running orders with an open incident (`INCIDENT`) or on an older version (`OUTDATED`), newest first (limit 1-50) | 200, 400 |
| `POST /ops/bulk` | Body `{"action": "RETRY_INCIDENTS", "orderIds": ["ORD-..."]}` (or `MOVE_TO_LATEST`; 1-50 orders): starts Camunda batch operations on exactly those orders' instances; `batches` and `skipped` (with reasons) | 202 when a batch started, 200 when there was nothing to do, 400 |
| `GET /ops/bulk?limit=10` | The latest bulk actions with their state, progress and each instance's result | 200, 400 |
| `GET /ops/bulk/{batchOperationKey}` | One bulk action started by this app | 200, 404 |
| `GET /ops/heatmap/{processId}?window=RUNNING` | Per step: `here` (instances there now), `incidents`, `completed`, `canceled`, `oldestSince`, and whether the newest version still has it; `window`: `RUNNING`, `DAY` (started in the last 24 hours) or `ALL`. Also `instances` and `withIncident` | 200, 400, 409 for an unknown process |
| `GET /ops/heatmap/{processId}/steps/{elementId}?limit=10` | The instances at that step, the longest-waiting first (limit 1-50), with their order where there is one | 200, 400, 409 |
| `GET /ops/heatmap/{processId}/diagram` | The newest version's BPMN XML | 200, 409 |
| `POST /shipping/quote` | Body `{"shippingCountry": "NL", "expressShipping": false, "items": [...]}`: evaluates the `shipping-carrier` decisions; `choice` (carrier, service, cost, days) and every evaluated decision with inputs and matched rule | 200, 400 |
| `GET /orders/{id}/shipping-decision` | What "Choose carrier" decided for the order, decision by decision; `decided: false` before the order ships | 200, 404 |
| `GET /orders/{id}/timeline` | Every step of the order's process instance and the instances it called: state, start, end, `durationMs`, incident; the instances; the 3 `slowest` steps. Also `GET /returns/{id}/timeline` and `GET /support-cases/{id}/timeline` | 200, 404 |
| `GET /ops/decisions` | Every DMN decision's newest version with its evaluations, failed evaluations and last evaluation | 200 |
| `GET /ops/decisions/{decisionId}?sample=200` | The newest table (inputs, outputs, rules) with each rule's matches in the latest evaluations (sample 1-300), `noMatch`, results by frequency, failed evaluations, versions in the sample | 200, 400, 404 |
| `GET /ops/decisions/{decisionId}/try?orderId=` | What to fill in to try a decision: its versions, the variables it needs (and the expressions that read them), and their values in the process instance that evaluated it last, or in the order's | 200, 400, 404 |
| `POST /ops/decisions/{decisionId}/try` | Evaluates the decision: `{"variables": {...}, "version": 5, "compareWith": 4}` (the newest without `version`). Each run has the output or the failure, and for every decision of the graph its inputs and matched rules | 200, 400, 404 |
| `GET /shipping/rates` | The rows of the newest shipping-carrier table: `version`, and per rule its conditions (zone, size, express) and results (carrier, service, cost, days) | 200 |
| `PUT /shipping/rates` | Body `{"baseVersion": 3, "note": "...", "rules": [{"ruleId": "Rule_DomesticSmall", "cost": 5.25}]}`: deploys the DMN with those results changed as a new version | 200, 400, 409 |
| `GET /shipping/rates/versions?limit=10` | The decision's versions, newest first, with who changed what (from the editor) | 200, 400 |
| `POST /shipping/rates/versions/{version}/restore` | Body `{"baseVersion": 4}`: deploys that version's DMN again as the newest version | 200, 404, 409 |
| `GET /shipping/rates/dmn` | The newest DMN as a file | 200 |
| `GET /ops/jobs` | Every job type (from the BPMN and the job search): jobs working, waiting, retrying, out of retries, BPMN errors (top error code), done, last worker, health; the jobs out of retries with their order | 200 |
| `GET /ops/jobs/{type}?limit=25` | The latest jobs of one type, any state (limit 1-100) | 200, 400 |
| `GET /ops/messages` | Every message of the app's processes: elements that receive it, correlation key expression, instances waiting now, messages received, last received; the latest messages received | 200 |
| `GET /ops/messages/declared` | The elements of the BPMN files that receive a message | 200 |
| `POST /ops/messages/correlate` | Correlate a message: `{"messageName": "DeliveryConfirmed", "correlationKey": "ORD-…", "variables": {}}`. Returns the instance that got it. 404 when nobody waits, 400 for start messages and unknown names | 200, 400, 404 |
| `GET /ops/cycle-times/{processId}?window=WEEK&targetMinutes=` | Cycle times of the instances completed in the window (`DAY`, `WEEK`, `MONTH`): percentiles, distribution, by end event, slowest, running (oldest, older than p90), steps by total time, share within the target (1-43200 minutes) | 200, 400, 404 |
| `GET /ops/throughput/{processId}?window=WEEK&zone=UTC` | Instances started, completed and cancelled in each hour (`DAY`) or day (`WEEK`, `MONTH`) of the time zone, and in progress at the end of it; the last bucket ends now | 200, 400, 404 |
| `GET /ops/processes/{processId}/changes?from=&to=` | What changed between two versions (default: the newest against the one before): elements added, removed, changed field by field, flows, whether the BPMN is identical, and the running instances of `from` a migration by id couldn't map | 200, 400, 404 |
| `GET /ops/find?name=&value=&match=EXACT\|CONTAINS&state=&processId=&limit=25` | Process instances of all processes with a variable of this value (any variable without `name`), newest first, with the matching variables and the order, return or case each is about | 200, 400 |
| `GET /ops/slow-steps?factor=2` | Instances waiting in a step longer than factor × the step's usual time (90th percentile of its completed runs in the last 30 days): per step and the 50 furthest over. 400 for a factor outside 1.5–10 | 200, 400 |
| `GET /ops/incidents` | Every open incident, grouped by cause (process, step, error type, message without ids, keys and stack trace): count, new in 24 hours, oldest and newest, versions, the latest message in full, the oldest 20 instances and what they are about, and up to 50 of this app's orders to retry with `POST /ops/bulk` | 200 |
| `GET /ops/timers` | The timers waiting in running instances: per timer event (count, by status, next due), the next to fire, how many are late | 200 |
| `GET /orders/{id}/timers` | The timers of the order's instance and the instance it called, with due time and status | 200, 404 |
| `GET /ops/cluster` | The Camunda cluster: status, latency, brokers, partitions (leader, replicas, health), usage metrics (today, 7 and 30 days), client settings, warnings | 200 |
| `GET /notifications?subjectType=&template=&limit=50` | The outbox: the latest customer messages (filter by `ORDER`, `RETURN`, `SUBSCRIPTION`, `CASE` and template), counts per template, repeated jobs not sent again | 200, 400 |
| `GET /orders/{id}/notifications` (also `/returns/{id}`, `/subscriptions/{id}`, `/support-cases/{id}`) | The messages sent about it, oldest first, with the job key, element and repeats | 200, 404 |
| `GET /orders/{id}/path?instance=`, `GET /returns/{id}/path`, `GET /support-cases/{id}/path` | The path of the instance (or, with `instance`, of an instance it called): elements reached with how often they completed, are active or were terminated, open incidents, sequence flows taken, the process definition key of its version, the instances of the family | 200, 404 |
| `GET /ops/diagrams/{processDefinitionKey}` | The BPMN XML of one deployed version (kept by the browser for an hour: a version never changes) | 200, 404 |
| `GET /orders/{id}/variables` | The variables of the order's instances by scope (process instance, steps with local variables, the shipping instance), what can be changed and why not | 200, 404 |
| `GET /orders/{id}/variables/{variableKey}` | The whole value of a variable the search cut short | 200, 404 |
| `GET /orders/{id}/modify?instance=` | The order's running instances, the steps active in one (the order's own by default) and the steps it can be moved to | 200, 404 |
| `POST /orders/{id}/modify` | Move: `{"instanceKey": 2251799813685251, "activate": "Task_ShipOrder", "terminate": [2251799813685300], "variables": "{\"shipNote\": \"re-shipped\"}"}`. 400 for a target that can't be started, a step that isn't active, or variables that aren't a JSON object; 404 for an instance that isn't the order's; 409 when Camunda refuses | 200, 400, 404, 409 |
| `PUT /orders/{id}/variables` | Change a variable of a running scope: `{"scopeKey": 2251799813685251, "name": "customerTier", "value": "\"VIP\""}` (the value is JSON). 400 for read-only names and invalid JSON, 404 for a variable that doesn't exist there, 409 when the scope has ended | 200, 400, 404, 409 |
| `GET /orders/{id}/messages`, `GET /returns/{id}/messages` | What the instance and the instances it called wait for (with the key) and the messages they received | 200, 404 |
| `GET /tasks?view=ALL&me=Anna&group=approvers&limit=50` | Open user tasks of the app's processes (`view`: `ALL`, `UNASSIGNED`, `MINE` for `me`, `OVERDUE`), with what each is about; counts `open`, `unassigned`, `overdue` | 200, 400 |
| `GET /tasks/{userTaskKey}` | One open task | 200, 404, 409 |
| `POST /tasks/{userTaskKey}/assignment` | Body `{"assignee": "Anna", "override": false}`: claim or assign; someone else's task needs `override: true` | 200, 400, 404, 409 |
| `DELETE /tasks/{userTaskKey}/assignment` | Unassign | 200, 404, 409 |
| `PATCH /tasks/{userTaskKey}` | Body `{"priority": 75, "dueDate": "2026-12-12T10:00:00Z"}` or `{"clearDueDate": true}` | 200, 400, 404, 409 |
| `GET /actuator/health` | Health check (no login needed) | 200 |

Errors use the standard `application/problem+json` format. If Camunda can't be reached, the API answers 502.

Request body of `POST /orders`: `customerEmail` (required), `amount` (required, > 0), `items` (1-50 of `{sku, quantity}`), optional `customerTier` (`STANDARD` or `VIP`), `paymentMethod`, `simulateShippingOutage`, `promoCode`, `giftCardCode`. In responses, `amount` is what was ordered and `total` what the customer pays after `discount` (null until the order is priced); `giftCardAmount` is the part the gift card paid, the rest was charged to the card.

## Start an order from the webhook

The start event is also an inbound webhook connector. Camunda 8 Run's connectors listen on port 8086:

```powershell
$body = @{ customerEmail = "anna@example.com"; amount = 75; items = @(@{ sku = "SKU-1"; quantity = 1 }) } | ConvertTo-Json
Invoke-RestMethod -Method Post -Uri http://localhost:8086/inbound/new-order -ContentType "application/json" -Body $body
```

You can send your own `orderId`; otherwise the process creates one starting with `WH-`. The order is stored with source `webhook`. The webhook has no authentication in this demo: turn on HMAC or basic auth in the start event's properties before exposing it.

## AI risk review (optional)

Orders that need approval (over 1000, not VIP) first go to an **AI agent connector**: Claude reads the order and answers with a recommendation (`APPROVE`, `REJECT` or `REVIEW`), a risk score and a reason. The approver sees this in the Tasklist form and still decides. If the AI can't run (no key, API error), the process marks the review as unavailable and continues to manual approval, so orders never get stuck.

To turn it on, get an API key from the Claude Console (https://platform.claude.com), then set it as an environment variable **before** starting Camunda 8 Run, because the connectors read their secrets at startup:

```powershell
[Environment]::SetEnvironmentVariable("ANTHROPIC_API_KEY", "<your key>", "User")
```

Open a new terminal, then restart Camunda (`.\scripts\camunda.ps1 stop`, then `start`). The key stays in the connectors runtime; the BPMN only references `{{secrets.ANTHROPIC_API_KEY}}`. The model is `claude-opus-5-5` by default; set `APP_AI_MODEL` to change it.

The same key lets Claude handle support cases ([agentic orchestration](#let-claude-handle-a-case-agentic-orchestration)). If the key is missing, both fall back: an order goes to manual approval, and a support case goes to a person.

## Try the other paths

Send one order per scenario (add `-ConfirmDelivery` to also finish the happy path):

```powershell
.\scripts\run-scenarios.ps1 -ConfirmDelivery
```

| Scenario | Body changes | What happens |
|---|---|---|
| Several items | `items = @(@{sku="SKU-1";quantity=1}, @{sku="SKU-2";quantity=3})` | One "Reserve stock" job per item (multi-instance) |
| Out of stock | a SKU starting with `OOS-` (discontinued) | Ends at "Order cancelled (no stock)"; stock of the other items is released |
| Back-order | a product with stock 0 and a reorder quantity above 0 (add one in the Inventory tab) | Waits at "Wait for stock or deadline"; about 20 seconds later the restock wakes it and it ships |
| Approval + AI review | `amount = 5000` | AI review, then a task in **Tasklist**: claim it, tick "Approve", complete |
| VIP skips approval | `amount = 5000; customerTier = "VIP"` | DMN returns `needsApproval = false` |
| Card declined | `paymentMethod = "DECLINED-CARD"` | BPMN error → "payment failed" path (no incident) |
| Customer changes the address | `POST /orders/{id}/address` | Non-interrupting event subprocess; refused once the parcel is with the carrier |
| Customer cancels | `POST /orders/{id}/cancel` | Event subprocess; card refunded by compensation if it was charged |
| Technical failure | `simulateShippingOutage = $true` | 3 failed attempts, 5 s apart → **incident in Operate** (shipping-process). Fix: set the variable to `false` in Operate, then Retry |
| Promo code | `promoCode = "SAVE20"` (amount 100 or more) | 20 EUR off; the code's use shows in the Promotions tab |
| Bundle deal | 5 or more units | 15 EUR off from the DMN table, no code needed |
| Return | Order delivered, then **Request return** in the dashboard | Label sent; "Item arrived at warehouse", then inspect: refund + restock, refund only (damaged) or rejected |
| Support case | Open an order, **Open support case** (topic "Late delivery") | A call back starts by itself; pick a refund, gift card or replacement in the **Support** tab; **Close case** cancels a call back still waiting |
| Late delivery | Don't confirm delivery | After 10 minutes the child process escalates; the customer is told about the delay and the order keeps waiting |

## Check everything end to end

With Camunda 8 Run and the app running, this script runs every scenario (API errors, dashboard login, cross-site protection, multi-instance, REST connector, approval through the API, cancellation with and without refund, card declined, incident, webhook, stock reserve/release/use-up, no overselling, automatic restock, returns with refund, restock, damage and rejection, promotions and promo codes, product recall, subscriptions with their timer, skip, pause, resume and cancel, gift cards with partial and full payment, compensation and a return, back-orders, supplier quotes, approval deadlines, fraud checks, four-eyes approval, the stock report, address changes, support cases, ops repairs and the process heatmap) and checks the results:

```powershell
.\scripts\verify-e2e.ps1
```

It only creates new orders, subscriptions, gift cards and its own test products and promo codes (named `E2E-...`), with one exception: to check migration it tries to move **one** running instance of the oldest order-process version that still has any to the newest version (Camunda refuses if it can't be mapped, and then nothing changes). It takes about 7 minutes. To also check that a return expires, start the app with a short deadline (`$env:APP_RETURN_SHIPPING_DEADLINE = "45s"`) and run the script with `-ReturnExpirySeconds 45`. Likewise for a back-order that gives up: `$env:APP_BACKORDER_MAX_WAIT = "45s"` and `-BackorderGiveUpSeconds 45`. And for an approval that is handed over to the managers: `$env:APP_APPROVAL_ESCALATE_AFTER = "30s"` (and `$env:APP_APPROVAL_REMIND_EVERY = "10s"`) with `-ApprovalEscalationSeconds 30`.

## Run the tests

```powershell
mvn test
```

- `OrderApiTest`: the REST API with security, validation, approval (including the approver and a four-eyes refusal), address changes and error responses (no Camunda needed)
- `RegistrationWorkerTest`, `ApprovalDenialTest`: when the four-eyes rule applies, reading a task listener's reason out of Camunda's error, and recognising a task that no longer exists
- `DashboardTest`: dashboard login, static files, config, and the cross-site request protection
- `OrderServiceTest`: the order database logic against in-memory H2, including the back-order deadline that never moves, the approval reminders and hand-over, and address changes before and after the parcel left
- `InventoryServiceTest`: reserving, releasing, using up stock, reorder level, idempotent deliveries, which products an order can wait for (H2)
- `InventoryApiTest`: the inventory API with validation, restock, 404 and 409
- `StockReportServiceTest`: the stock report's rules, one report per process instance, keeping only the newest, and that the schedule matches the timer start event (H2)
- `StockReportApiTest`: the stock report API: listing and "Run report now"
- `ReturnServiceTest`: return rules (delivered only, window, one return per order) and idempotent refund and restock (H2)
- `ReturnApiTest`: the returns API with validation, 404, 409 and the calls into Camunda
- `PromotionServiceTest`: pricing rules, promo code checks, using a code once and giving it back (H2)
- `PromotionApiTest`: the promotions API with quote, validation, 404 and 502
- `RecallServiceTest`: recall once, quarantine, notices and free returns that a retried job doesn't repeat (H2)
- `RecallApiTest`: the recall API with validation, 404, 409, and undoing the recall when Camunda is down
- `GiftCardServiceTest`: codes, paying what the card can, compensation and return credits that a retried job doesn't repeat (H2)
- `GiftCardApiTest`: the gift card API with validation and 404
- `FraudServiceTest`: the three fraud checks: blocklisted and disposable domains, order velocity per address, gift cards used by other customers (H2)
- `QuoteServiceTest`: asking each supplier once, answers in time or too late, one purchase order per request, the simulated suppliers (H2)
- `QuoteApiTest`: the supplier quotes API with validation, 404 and 409
- `SupportCaseServiceTest`: support case rules (one open case per order, refund and goodwill limits, replacement only once shipped, one call back at a time), steps that a retried job doesn't repeat, closing cancels what is still waiting, and a return refunding only what support hasn't (H2)
- `SupportApiTest`: the support case API with validation, 409, and a step that Camunda couldn't start
- `MigrationPlannerTest`: reading flow nodes and their names from BPMN (no external entities), mapping only what kept its id and type, and Camunda's refusal reason without the technical wrapping
- `RepairOptionsTest`: which repairs an order offers depending on where its instance is, and why one isn't offered
- `HeatmapApiTest`: the heatmap API: windows, who waits at a step, the diagram, validation and 409
- `OpsApiTest`: the repair and migration API with validation, the operator's name, 409 reasons and the batch cap
- `SubscriptionServiceTest`: interval rules, the schedule, counting orders once, skip/pause/resume, stopping after two failures (H2)
- `SubscriptionApiTest`: the subscription API with validation, 404, 409, and undoing a subscription when Camunda is down
- `OrderProcessTest`: all eight processes against a real Camunda engine in Docker (Camunda Process Test), with the connectors mocked, including the repairs (incident retry, skipping a step and re-running the AI review by modification) and the heatmap counting a waiting order. **Skipped automatically when Docker isn't running.**

## Run everything with Docker Compose

```powershell
docker compose up --build
```

This starts Elasticsearch, Camunda (engine, Operate, Tasklist), connectors and this app. Stop Camunda 8 Run first, because both use ports 26500, 9600 and 8086. URLs: dashboard http://localhost:8081, Operate http://localhost:8088/operate (`demo` / `demo`), webhook http://localhost:8086/inbound/new-order. Set `ANTHROPIC_API_KEY` and `APP_API_PASSWORD` in your shell first if you want them. This setup is for local development; use Camunda's Helm charts for production.

## Configuration

All settings are in `src/main/resources/application.yaml` and can be overridden with environment variables:

| Variable | Default | Meaning |
|---|---|---|
| `APP_API_USERNAME`, `APP_API_PASSWORD` | `api`, `api-secret` | Login for the REST API. **Change the password** outside local demos (the app logs a warning while the default is in use). |
| `CAMUNDA_REST_ADDRESS`, `CAMUNDA_GRPC_ADDRESS` | `http://localhost:8080`, `http://localhost:26500` | Where Camunda runs |
| `ORDERS_DB_URL` | H2 file in `%USERPROFILE%\.camunda8-order-demo` | Order database (any JDBC URL works with the right driver) |
| `APP_AI_MODEL` | `claude-opus-5-5` | Claude model for the AI review |
| `APP_OPERATE_URL`, `APP_TASKLIST_URL`, `APP_WEBHOOK_URL` | Camunda 8 Run addresses | Links shown in the dashboard |
| `APP_SUPPLIER_LEAD_TIME` | `20s` | Standard delivery time of a restock (ACME; Bolt takes 0.4×, Cargo 1.5×) |
| `APP_QUOTE_DEADLINE` | `15s` | How long a restock waits for supplier quotes |
| `APP_QUOTES_ENOUGH` | `2` | How many quotes are enough to stop waiting (1-3) |
| `APP_SIMULATE_SUPPLIERS` | `true` | The three suppliers answer by themselves; `false` to answer with `POST /quotes/{rfqId}/{supplier}` |
| `APP_RETURN_WINDOW` | `14d` | How long after delivery a return can be requested |
| `APP_RETURN_SHIPPING_DEADLINE` | `14d` | How long the customer then has to send the item back before the return expires |
| `APP_BACKORDER_MAX_WAIT` | `7d` | How long an order waits for out-of-stock items to be restocked before it is cancelled |
| `APP_APPROVAL_REMIND_EVERY` | `2m` | How often "Approve order" reminds whoever may decide (up to 3 times) |
| `APP_APPROVAL_ESCALATE_AFTER` | `5m` | When the approval is due; after that it is handed over to the group `managers` |
| `APP_APPROVAL_FOUR_EYES_FROM` | `10000` | From this amount (EUR), two different people must approve |
| `APP_STOCK_REPORT_SLOW_AFTER` | `1h` | The stock report lists a product with stock as "not selling" when nothing sold for this long |
| `APP_STOCK_REPORT_KEEP` | `20` | How many stock reports to keep |
| `APP_FRAUD_BLOCKED_DOMAINS` | `blocked.test` | E-mail domains whose orders are blocked (comma-separated) |
| `APP_DIGEST_RECIPIENT` | `ops@example.com` | Who gets the daily ops digest |
| `APP_STOCK_COUNT_APPROVE_FROM` | `5` | A stock count difference of this many units or more needs a manager |
| `APP_STOCK_COUNT_WITHIN` | `PT8H` | How long the shelves of a stock count may take (ISO 8601 duration) |
| `APP_WEBHOOKS_MAX_ATTEMPTS` | `5` | Attempts of one webhook delivery before it gives up |
| `APP_WEBHOOKS_CHECK_EVERY` | `3s` | How often new customer messages are handed to the webhooks |
| `APP_ACTIVITY_KEEP_DAYS` | `90` | How many days the change history keeps |
| `APP_TRACKING_SECRET` | (derived from the API password) | Key that signs the customers' tracking links |
| `APP_FEEDBACK_ASK_AFTER` | `PT20S` | How long after the delivery feedback-process asks the customer (ISO 8601 duration; a day in a real shop: `P1D`) |
| `APP_FEEDBACK_ANSWER_WITHIN` | `P7D` | How long the answer may take before the feedback ends without one |
| `APP_WAITLIST_CHECK_EVERY` | `5s` | How often the app looks for waiting customers whose product is back in stock |
| `APP_FRAUD_VELOCITY_LIMIT`, `APP_FRAUD_VELOCITY_WINDOW` | `5`, `10m` | This many other orders from one address within the window are a red flag (checked from 500 EUR) |

For Camunda SaaS, set `camunda.client.mode: saas` and the client credentials from the Console.

## Good practices this sample follows

- **Business errors are BPMN errors** (modeled and visible in the diagram); **technical errors are retried** and become incidents.
- **Workers are idempotent**: a job can run more than once, so payment and refund reuse an earlier result for the same `orderId`, and the database uses optimistic locking. Rows that the API and a worker can update at the same time (orders, returns, products, promo codes) are locked first, so neither side fails.
- **Search data lags behind the engine**: completing a user task from the app retries the search for a few seconds, because a task that was just created may not be searchable yet.
- **External calls degrade gracefully**: the REST and AI connectors retry, then raise a BPMN error that the process handles instead of getting stuck.
- **Compensation instead of manual cleanup**: cancelling after payment refunds automatically, and failed orders put back their stock and promo code. A recall reuses the same compensation handlers.
- **Sagas: every step that changes something has its own undo**: paying with a gift card and then a card are two steps with two compensation handlers, so a declined card only has to trigger the undo events that already exist.
- **Signals for one-to-many, messages for one-to-one**: the recall doesn't need to know which orders are running; each order decides for itself whether it's affected.
- **Business rules in DMN, not in code**: approvals and promotions are decision tables you can change and redeploy.
- **Correlation by business key** (`orderId`, `subscriptionId`), and message TTLs cover messages that arrive early.
- **Long-running instances keep their schedule in data**: the subscription's timer date is a variable the workers compute, so changing a schedule (skip, resume) is just a new date, and the database stays the source of truth for counts and status.
- **Secrets stay out of the process**: the AI key is a connector secret, not a process variable.
