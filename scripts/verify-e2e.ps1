<#
  End-to-end check of every scenario against a running stack (Camunda 8 Run + this app).
  Each scenario is asserted; the script prints PASS/FAIL per check and exits 1 on any failure.
  It only creates new orders: it never deletes or changes existing data.

  Usage (from the project folder; Camunda 8 Run and the app must be running):
    .\scripts\verify-e2e.ps1
    .\scripts\verify-e2e.ps1 -Password my-api-password
    .\scripts\verify-e2e.ps1 -ReturnExpirySeconds 45   # app started with APP_RETURN_SHIPPING_DEADLINE=45s
    .\scripts\verify-e2e.ps1 -BackorderGiveUpSeconds 45   # app started with APP_BACKORDER_MAX_WAIT=45s
    .\scripts\verify-e2e.ps1 -ApprovalEscalationSeconds 30   # app started with APP_APPROVAL_ESCALATE_AFTER=30s (and e.g. APP_APPROVAL_REMIND_EVERY=10s)

  Takes about 7 minutes (the AI review and shipping outage retries use backoffs; a subscription waits for its 30 s timer).
#>
param(
  [string]$BaseUrl = "http://localhost:8081",
  [string]$WebhookUrl = "http://localhost:8086/inbound/new-order",
  # Camunda's REST API (c8run: unprotected), to check what Camunda itself has
  [string]$CamundaUrl = "http://localhost:8080",
  [string]$User = "api",
  [string]$Password = $(if ($env:APP_API_PASSWORD) { $env:APP_API_PASSWORD } else { "api-secret" }),
  [int]$TimeoutSeconds = 60,
  # Set to the app's APP_RETURN_SHIPPING_DEADLINE (in seconds) to also check that an unsent return expires
  [int]$ReturnExpirySeconds = 0,
  # Set to the app's APP_BACKORDER_MAX_WAIT (in seconds) to also check that a back-order gives up at its deadline
  [int]$BackorderGiveUpSeconds = 0,
  # Set to the app's APP_APPROVAL_ESCALATE_AFTER (in seconds) to also check the reminders and the hand-over to managers
  [int]$ApprovalEscalationSeconds = 0
)

$ErrorActionPreference = "Stop"
$script:failures = 0
$token = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes("${User}:${Password}"))
$auth = @{ Authorization = "Basic $token" }

function Check($name, [bool]$ok, $detail = "") {
  if ($ok) { Write-Host "  PASS  $name" -ForegroundColor Green }
  else { Write-Host "  FAIL  $name $detail" -ForegroundColor Red; $script:failures++ }
}

# Returns the HTTP status code of a request, without throwing on 4xx/5xx
function Get-StatusCode($method, $url, $body = $null, $headers = $auth) {
  try {
    $params = @{ Method = $method; Uri = $url; Headers = $headers; UseBasicParsing = $true }
    if ($body) { $params.Body = $body; $params.ContentType = "application/json" }
    return [int](Invoke-WebRequest @params).StatusCode
  } catch {
    if ($_.Exception.Response) { return [int]$_.Exception.Response.StatusCode }
    throw
  }
}

function New-Order($body) {
  $json = $body | ConvertTo-Json -Depth 5
  (Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders" -Headers $auth -ContentType "application/json" -Body $json).orderId
}

function Get-Order($orderId) {
  Invoke-RestMethod -Uri "$BaseUrl/orders/$orderId" -Headers $auth
}

# Polls GET /orders/{id} until the condition is true (Camunda's search data lags a little)
function Wait-Order($orderId, [scriptblock]$condition) {
  $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
  do {
    try { $o = Get-Order $orderId; if (& $condition $o) { return $o } } catch { }
    Start-Sleep -Milliseconds 1000
  } while ((Get-Date) -lt $deadline)
  return $o
}

function Has-Step($o, $elementId) { @($o.process.activeSteps | Where-Object { $_.elementId -eq $elementId }).Count -gt 0 }

function Post-Action($orderId, $action) {
  Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders/$orderId/$action" -Headers $auth | Out-Null
}

$item = @(@{ sku = "SKU-1"; quantity = 1 })
$email = "anna.e2e@example.com"   # only this script orders with it, so it can tell its own older orders apart
# The script places many orders from $email within minutes, which the fraud velocity check (from 500 EUR)
# would flag; the VIP order that must skip approval therefore gets an address of its own.
$vipEmail = "vip-$(Get-Random -Maximum 99999999)@example.com"

Write-Host "`nAPI basics"
Check "401 without credentials" ((Get-StatusCode GET "$BaseUrl/orders" $null @{}) -eq 401)
Check "400 for an invalid order" ((Get-StatusCode POST "$BaseUrl/orders" '{"customerEmail":"x","amount":-1,"items":[]}') -eq 400)
Check "404 for an unknown order" ((Get-StatusCode GET "$BaseUrl/orders/NOPE-123") -eq 404)
Check "health is public" ((Get-StatusCode GET "$BaseUrl/actuator/health" $null @{}) -eq 200)
Check "dashboard asks for login" ((Get-StatusCode GET "$BaseUrl/" $null @{}) -eq 401)
Check "dashboard served after login" ((Get-StatusCode GET "$BaseUrl/index.html") -eq 200)
Check "cross-site write blocked (403)" ((Get-StatusCode POST "$BaseUrl/orders/NOPE-123/cancel" $null ($auth + @{ Origin = "http://evil.example" })) -eq 403)

Write-Host "`nStarting scenarios..."
$happy    = New-Order @{ customerEmail = $email; amount = 250; items = @(@{ sku = "SKU-1"; quantity = 2 }, @{ sku = "SKU-2"; quantity = 1 }, @{ sku = "SKU-3"; quantity = 5 }) }
$oos      = New-Order @{ customerEmail = $email; amount = 100; items = @(@{ sku = "SKU-1"; quantity = 1 }, @{ sku = "OOS-9"; quantity = 1 }) }
$approval = New-Order @{ customerEmail = $email; amount = 5000; items = $item }
$approve  = New-Order @{ customerEmail = $email; amount = 4000; items = $item }
$vip      = New-Order @{ customerEmail = $vipEmail; amount = 5000; customerTier = "VIP"; items = $item }
$declined = New-Order @{ customerEmail = $email; amount = 80; paymentMethod = "DECLINED-CARD"; items = $item }
$refund   = New-Order @{ customerEmail = $email; amount = 90; items = $item }
$outage   = New-Order @{ customerEmail = $email; amount = 60; simulateShippingOutage = $true; items = $item }
$webhookId = "WH-E2E-" + (Get-Random -Maximum 99999999)
Invoke-RestMethod -Method Post -Uri $WebhookUrl -ContentType "application/json" -Body (@{
    orderId = $webhookId; customerEmail = $email; amount = 75; items = $item } | ConvertTo-Json -Depth 5) | Out-Null

Write-Host "`n1. Happy path (3 items, multi-instance) + REST connector + call activity + delivery message"
$o = Wait-Order $happy { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" }
Check "waits for delivery in shipping-process (call activity)" (Has-Step $o "ReceiveTask_AwaitDelivery")
Check "status SHIPPED with tracking number" ($o.order.status -eq "SHIPPED" -and $o.order.trackingNumber)
Post-Action $happy "delivery-confirmed"
$o = Wait-Order $happy { param($o) $o.order.status -eq "COMPLETED" }
Check "COMPLETED after delivery confirmation" ($o.order.status -eq "COMPLETED")
# amountUsd is saved with the final notification, so it shows once the order is completed
Check "REST connector converted EUR to USD (amountUsd=$($o.order.amountUsd))" ($null -ne $o.order.amountUsd)
Check "409 when cancelling a completed order" ((Get-StatusCode POST "$BaseUrl/orders/$happy/cancel") -eq 409)

Write-Host "`n2. Out of stock (one of two items)"
$o = Wait-Order $oos { param($o) $o.order.status -eq "CANCELLED_NO_STOCK" }
Check "CANCELLED_NO_STOCK" ($o.order.status -eq "CANCELLED_NO_STOCK")
Check "no payment taken" (-not $o.order.transactionId)

Write-Host "`n3. Large order: AI review, then approval task (then cancelled by customer)"
$o = Wait-Order $approval { param($o) Has-Step $o "UserTask_ApproveOrder" }
Check "waits for 'Approve order' in Tasklist" (Has-Step $o "UserTask_ApproveOrder")
Post-Action $approval "cancel"
$o = Wait-Order $approval { param($o) $o.order.status -eq "CANCELLED" }
Check "cancel during approval -> CANCELLED (event subprocess)" ($o.order.status -eq "CANCELLED")
Check "no refund needed (nothing was charged)" (-not $o.order.refundId)

Write-Host "`n3b. Large order approved through the API (as the dashboard does)"
$o = Wait-Order $approve { param($o) Has-Step $o "UserTask_ApproveOrder" }
Check "AI review result available (recommendation=$($o.process.aiReview.recommendation))" ($null -ne $o.process.aiReview.recommendation)
$deadline = (Get-Date).AddSeconds(20); $approved = $false
do {  # the task search can lag a moment behind the engine (409 until then)
  try {
    Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders/$approve/approval" -Headers $auth -ContentType "application/json" `
      -Body '{"approved": true, "comment": "verified by e2e"}' | Out-Null
    $approved = $true
  } catch { Start-Sleep -Seconds 1 }
} until ($approved -or (Get-Date) -gt $deadline)
Check "approval accepted (202)" $approved
$o = Wait-Order $approve { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" }
Check "approved order paid and shipping" ($o.order.transactionId -and (Has-Step $o "ReceiveTask_AwaitDelivery"))
Check "409 when approving again" ((Get-StatusCode POST "$BaseUrl/orders/$approve/approval" '{"approved": true}') -eq 409)

Write-Host "`n4. VIP skips approval"
$o = Wait-Order $vip { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" }
Check "goes straight to shipping" (Has-Step $o "ReceiveTask_AwaitDelivery")

Write-Host "`n5. Card declined (BPMN error)"
$o = Wait-Order $declined { param($o) $o.order.status -eq "PAYMENT_FAILED" }
Check "PAYMENT_FAILED" ($o.order.status -eq "PAYMENT_FAILED")

Write-Host "`n6. Cancel after payment (compensation refund)"
$o = Wait-Order $refund { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" }
Post-Action $refund "cancel"
$o = Wait-Order $refund { param($o) $o.order.status -eq "CANCELLED" -and $o.order.refundId }
Check "CANCELLED" ($o.order.status -eq "CANCELLED")
Check "card refunded (refundId=$($o.order.refundId))" ($null -ne $o.order.refundId)

Write-Host "`n7. Shipping outage (retries, then incident)"
$o = Wait-Order $outage { param($o) $o.process.hasIncident }
Check "incident visible in GET /orders/{id}" ($o.process.hasIncident -eq $true)

Write-Host "`n8. Order started by the inbound webhook connector"
$o = Wait-Order $webhookId { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" }
Check "webhook order stored with source 'webhook'" ($o.order.source -eq "webhook")
Check "webhook order reached shipping" (Has-Step $o "ReceiveTask_AwaitDelivery")
Post-Action $webhookId "delivery-confirmed"
$o = Wait-Order $webhookId { param($o) $o.order.status -eq "COMPLETED" }
Check "webhook order COMPLETED" ($o.order.status -eq "COMPLETED")

Write-Host "`n9. Inventory: reserve, use up on shipping, release on failure and cancel, no overselling"
function Get-Product($sku) { Invoke-RestMethod -Uri "$BaseUrl/inventory/$sku" -Headers $auth }
function Save-Product($sku, $name, $stock, $level, $qty) {
  $body = @{ name = $name; stock = $stock; reorderLevel = $level; reorderQuantity = $qty } | ConvertTo-Json
  Invoke-RestMethod -Method Put -Uri "$BaseUrl/inventory/$sku" -Headers $auth -ContentType "application/json" -Body $body
}
function Wait-Product($sku, [scriptblock]$condition) {
  $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
  do { $p = Get-Product $sku; if (& $condition $p) { return $p }; Start-Sleep -Milliseconds 1000 } while ((Get-Date) -lt $deadline)
  return $p
}
Check "inventory lists the demo products" (@(Invoke-RestMethod -Uri "$BaseUrl/inventory" -Headers $auth | Where-Object { $_.sku -eq "SKU-1" }).Count -eq 1)
$suffix = Get-Random -Maximum 99999999
$skuA = "E2E-A-$suffix"; $skuB = "E2E-B-$suffix"
Save-Product $skuA "E2E product (no restock)" 5 0 0 | Out-Null
Save-Product $skuB "E2E product (restocks)" 3 2 10 | Out-Null

$ship = New-Order @{ customerEmail = $email; amount = 40; items = @(@{ sku = $skuA; quantity = 2 }) }
$o = Wait-Order $ship { param($o) (Has-Step $o "ReceiveTask_AwaitDelivery") -and ($o.reservations[0].status -eq "COMMITTED") }
Check "shipped order used up its stock (stock 5 -> 3, COMMITTED)" (((Get-Product $skuA).stock -eq 3) -and ($o.reservations[0].status -eq "COMMITTED"))

$mixed = New-Order @{ customerEmail = $email; amount = 40; items = @(@{ sku = $skuA; quantity = 1 }, @{ sku = "OOS-9"; quantity = 1 }) }
$o = Wait-Order $mixed { param($o) $o.order.status -eq "CANCELLED_NO_STOCK" -and $o.reservations[0].status -eq "RELEASED" }
Check "out-of-stock order released the other item (compensation)" ($o.reservations[0].status -eq "RELEASED" -and (Get-Product $skuA).stock -eq 3)
Check "unavailable line explains why ($($o.reservations[1].reason))" ($o.reservations[1].status -eq "UNAVAILABLE")

$held = New-Order @{ customerEmail = $email; amount = 5000; items = @(@{ sku = $skuA; quantity = 1 }) }
$o = Wait-Order $held { param($o) Has-Step $o "UserTask_ApproveOrder" }
Check "order waiting for approval holds its stock (3 -> 2)" ((Get-Product $skuA).stock -eq 2)
Post-Action $held "cancel"
$o = Wait-Order $held { param($o) $o.order.status -eq "CANCELLED" -and $o.reservations[0].status -eq "RELEASED" }
Check "cancel released the stock (2 -> 3)" ($o.reservations[0].status -eq "RELEASED" -and (Get-Product $skuA).stock -eq 3)

$tooMany = New-Order @{ customerEmail = $email; amount = 40; items = @(@{ sku = $skuA; quantity = 4 }) }
$o = Wait-Order $tooMany { param($o) $o.order.status -eq "CANCELLED_NO_STOCK" }
Check "no overselling: 4 of 3 refused ($($o.reservations[0].reason))" ($o.order.status -eq "CANCELLED_NO_STOCK" -and (Get-Product $skuA).stock -eq 3)

Write-Host "`n10. Low stock starts the restock process (message start event, one per SKU)"
$low = New-Order @{ customerEmail = $email; amount = 40; items = @(@{ sku = $skuB; quantity = 1 }) }
$p = Wait-Product $skuB { param($p) $p.status -eq "RESTOCKING" }
Check "reorder level reached -> RESTOCKING" ($p.status -eq "RESTOCKING")
Check "second restock request while one runs: accepted, Camunda starts no duplicate" ((Get-StatusCode POST "$BaseUrl/inventory/$skuB/restock") -eq 202)
$p = Wait-Product $skuB { param($p) $p.stock -ge 12 -and -not $p.restockRequested }
Check "supplier delivered once: stock 2 -> 12 (got $($p.stock))" ($p.stock -eq 12 -and $p.status -eq "OK")
Check "409 when restocking a discontinued product" ((Get-StatusCode POST "$BaseUrl/inventory/$skuA/restock") -eq 409)
Check "404 when restocking an unknown product" ((Get-StatusCode POST "$BaseUrl/inventory/NOPE-$suffix/restock") -eq 404)

Write-Host "`n11. Returns (return-process: label, wait for parcel or deadline, inspection user task, refund + restock)"
function Get-Return($returnId) { Invoke-RestMethod -Uri "$BaseUrl/returns/$returnId" -Headers $auth }
function Wait-Return($returnId, [scriptblock]$condition, [int]$seconds = $TimeoutSeconds) {
  $deadline = (Get-Date).AddSeconds($seconds)
  do {
    try { $r = Get-Return $returnId; if (& $condition $r) { return $r } } catch { }
    Start-Sleep -Milliseconds 1000
  } while ((Get-Date) -lt $deadline)
  return $r
}
function Request-Return($orderId, $reason) {
  $json = @{ reason = $reason; comment = "e2e" } | ConvertTo-Json
  (Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders/$orderId/returns" -Headers $auth -ContentType "application/json" -Body $json).returnId
}
function Send-Inspection($returnId, $accepted, $condition, $note) {
  $json = @{ accepted = $accepted; condition = $condition; note = $note } | ConvertTo-Json
  Invoke-RestMethod -Method Post -Uri "$BaseUrl/returns/$returnId/inspection" -Headers $auth -ContentType "application/json" -Body $json | Out-Null
}
function Receive-AndInspect($returnId, $accepted, $condition, $note) {
  Wait-Return $returnId { param($r) $r.return.status -eq "AWAITING_ITEM" } | Out-Null
  Invoke-RestMethod -Method Post -Uri "$BaseUrl/returns/$returnId/item-received" -Headers $auth | Out-Null
  Wait-Return $returnId { param($r) @($r.process.activeSteps | Where-Object { $_.elementId -eq "UserTask_InspectReturn" }).Count -gt 0 } | Out-Null
  Send-Inspection $returnId $accepted $condition $note
}

$skuR = "E2E-R-$suffix"
Save-Product $skuR "E2E product (returns)" 10 0 0 | Out-Null
Check "409 when returning an order that isn't delivered" ((Get-StatusCode POST "$BaseUrl/orders/$ship/returns" '{"reason":"CHANGED_MIND"}') -eq 409)
Check "400 for an unknown return reason" ((Get-StatusCode POST "$BaseUrl/orders/$ship/returns" '{"reason":"BORED"}') -eq 400)
Check "404 for an unknown return" ((Get-StatusCode GET "$BaseUrl/returns/RET-NOPE") -eq 404)

$retOrders = @(1..4 | ForEach-Object { New-Order @{ customerEmail = $email; amount = 40; items = @(@{ sku = $skuR; quantity = $(if ($_ -eq 1) { 2 } else { 1 }) }) } })
foreach ($id in $retOrders) { Wait-Order $id { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null; Post-Action $id "delivery-confirmed" }
foreach ($id in $retOrders) { Wait-Order $id { param($o) $o.order.status -eq "COMPLETED" } | Out-Null }
$o = Get-Order $retOrders[0]
Check "delivered order shows its return window" ($o.order.status -eq "COMPLETED" -and $o.returnWindowEndsAt -and @($o.returns).Count -eq 0)
Check "four delivered orders used 5 units (10 -> 5)" ((Get-Product $skuR).stock -eq 5)

$retAccept = Request-Return $retOrders[0] "CHANGED_MIND"
$retReject = Request-Return $retOrders[1] "NOT_AS_DESCRIBED"
$retDamaged = Request-Return $retOrders[2] "DAMAGED"
Check "return requested ($retAccept), a second one for the same order is refused (409)" ($retAccept -and (Get-StatusCode POST "$BaseUrl/orders/$($retOrders[0])/returns" '{"reason":"OTHER"}') -eq 409)
$r = Wait-Return $retAccept { param($r) $r.return.status -eq "AWAITING_ITEM" }
Check "label created and sent -> AWAITING_ITEM ($($r.return.returnLabel))" ($r.return.status -eq "AWAITING_ITEM" -and $r.return.returnLabel -like "RL-*")
Check "inspection before the parcel arrived is refused (409)" ((Get-StatusCode POST "$BaseUrl/returns/$retAccept/inspection" '{"accepted":true,"condition":"AS_NEW"}') -eq 409)

Receive-AndInspect $retAccept $true "AS_NEW" ""
Check "second 'item received' is refused (409)" ((Get-StatusCode POST "$BaseUrl/returns/$retAccept/item-received") -eq 409)
$r = Wait-Return $retAccept { param($r) $r.return.status -eq "REFUNDED" -and $r.process.state -eq "COMPLETED" }
Check "accepted return refunded 40 EUR and finished" ($r.return.status -eq "REFUNDED" -and [double]$r.return.refundAmount -eq 40 -and $r.return.refundId -like "RF-*" -and $r.process.state -eq "COMPLETED")
Check "returned items back in stock (5 -> 7)" ($r.return.restocked -and (Get-Product $skuR).stock -eq 7)

Receive-AndInspect $retReject $false "USED" "Worn, not as described"
$r = Wait-Return $retReject { param($r) $r.return.status -eq "REJECTED" }
Check "rejected return: no refund, note kept" ($r.return.status -eq "REJECTED" -and -not $r.return.refundId -and $r.return.inspectionNote -eq "Worn, not as described")

Receive-AndInspect $retDamaged $true "DAMAGED" "Cracked"
$r = Wait-Return $retDamaged { param($r) $r.return.status -eq "REFUNDED" }
Check "damaged return refunded but not restocked (stock stays 7)" ($r.return.status -eq "REFUNDED" -and -not $r.return.restocked -and $r.return.condition -eq "DAMAGED" -and (Get-Product $skuR).stock -eq 7)
$o = Get-Order $retOrders[0]
Check "order detail lists its return" (@($o.returns).Count -eq 1 -and $o.returns[0].returnId -eq $retAccept)

if ($ReturnExpirySeconds -gt 0) {
  $retExpire = Request-Return $retOrders[3] "OTHER"
  $r = Wait-Return $retExpire { param($r) $r.return.status -eq "EXPIRED" } ($ReturnExpirySeconds + $TimeoutSeconds)
  Check "return expires when the parcel doesn't arrive in time" ($r.return.status -eq "EXPIRED" -and $r.process.state -eq "COMPLETED")
  Check "an expired return can be requested again (201)" ((Get-StatusCode POST "$BaseUrl/orders/$($retOrders[3])/returns" '{"reason":"OTHER"}') -eq 201)
} else {
  Write-Host "  SKIP  return expiry (run with -ReturnExpirySeconds and a short APP_RETURN_SHIPPING_DEADLINE)"
}

Write-Host "`n12. Promotions (DMN with COLLECT hit policy, promo codes, compensation gives the code back)"
function Post-Json($path, $body) {
  Invoke-RestMethod -Method Post -Uri "$BaseUrl$path" -Headers $auth -ContentType "application/json" -Body ($body | ConvertTo-Json -Depth 5)
}
function Save-Code($code, $type, $value, $max) {
  $json = @{ description = "E2E $code"; type = $type; value = $value; minOrderAmount = 0; maxRedemptions = $max; active = $true } | ConvertTo-Json
  Invoke-RestMethod -Method Put -Uri "$BaseUrl/promo-codes/$code" -Headers $auth -ContentType "application/json" -Body $json
}
function Get-Code($code) { Invoke-RestMethod -Uri "$BaseUrl/promo-codes/$code" -Headers $auth }

$q = Post-Json "/promotions/quote" @{ customerTier = "VIP"; amount = 600; items = @(@{ sku = "SKU-1"; quantity = 5 }) }
Check "quote: VIP + 500 EUR + 5 items -> best % (10) + 15 EUR = 75 off ($($q.total))" ([double]$q.discount -eq 75 -and [double]$q.total -eq 525 -and @($q.applied).Count -eq 2)
$q = Post-Json "/promotions/quote" @{ amount = 60; items = @(@{ sku = "SKU-1"; quantity = 1 }) }
Check "quote: no deal for a small standard order" ([double]$q.discount -eq 0 -and @($q.applied).Count -eq 0)

$codeHalf = "E2E-HALF-$suffix"; $codeOnce = "E2E-ONCE-$suffix"
Save-Code $codeHalf "PERCENT" 50 1 | Out-Null
Save-Code $codeOnce "FIXED" 10 1 | Out-Null
$promo = New-Order @{ customerEmail = $email; amount = 100; items = $item; promoCode = $codeHalf.ToLower() }
$o = Wait-Order $promo { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" }
Check "promo code applied: 100 -> 50 charged" ([double]$o.order.total -eq 50 -and [double]$o.order.discount -eq 50 -and $o.order.promoCodeStatus -eq "APPLIED")
$c = Get-Code $codeHalf
Check "code used once and now USED_UP" ($c.redemptions -eq 1 -and $c.status -eq "USED_UP")
Check "400 when the code is used up" ((Get-StatusCode POST "$BaseUrl/orders" (@{ customerEmail = $email; amount = 100; items = $item; promoCode = $codeHalf } | ConvertTo-Json -Depth 5)) -eq 400)
Check "400 for an expired code" ((Get-StatusCode POST "$BaseUrl/orders" (@{ customerEmail = $email; amount = 100; items = $item; promoCode = "SUMMER15" } | ConvertTo-Json -Depth 5)) -eq 400)
Check "404 for an unknown code" ((Get-StatusCode GET "$BaseUrl/promo-codes/NOPE-$suffix") -eq 404)

$failed = New-Order @{ customerEmail = $email; amount = 100; items = @(@{ sku = "OOS-9"; quantity = 1 }); promoCode = $codeOnce }
$o = Wait-Order $failed { param($o) $o.order.status -eq "CANCELLED_NO_STOCK" }
$c = Get-Code $codeOnce
Check "out-of-stock order gave its code back (compensation)" ($o.order.status -eq "CANCELLED_NO_STOCK" -and $c.redemptions -eq 0 -and $c.status -eq "ACTIVE")

Write-Host "`n13. Product recall (signal broadcast to every running order; delivered customers get a free return)"
function Get-Recall($recallId) { Invoke-RestMethod -Uri "$BaseUrl/recalls/$recallId" -Headers $auth }
function Wait-Recall($recallId, [scriptblock]$condition) {
  $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
  do {
    try { $r = Get-Recall $recallId; if (& $condition $r) { return $r } } catch { }
    Start-Sleep -Milliseconds 1000
  } while ((Get-Date) -lt $deadline)
  return $r
}

$skuX = "E2E-X-$suffix"; $skuY = "E2E-Y-$suffix"; $codeRecall = "E2E-RC-$suffix"
Save-Product $skuX "E2E product (recalled)" 10 0 0 | Out-Null
Save-Product $skuY "E2E product (not recalled)" 10 0 0 | Out-Null
Save-Code $codeRecall "FIXED" 5 1 | Out-Null

$recDelivered = New-Order @{ customerEmail = $email; amount = 40; items = @(@{ sku = $skuX; quantity = 2 }) }
$recTransit   = New-Order @{ customerEmail = $email; amount = 40; items = @(@{ sku = $skuX; quantity = 1 }); promoCode = $codeRecall }
$recHeld      = New-Order @{ customerEmail = $email; amount = 5000; items = @(@{ sku = $skuX; quantity = 3 }) }
$recOther     = New-Order @{ customerEmail = $email; amount = 5000; items = @(@{ sku = $skuY; quantity = 1 }) }
Wait-Order $recDelivered { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
Post-Action $recDelivered "delivery-confirmed"
$o = Wait-Order $recDelivered { param($o) $o.order.status -eq "COMPLETED" }
Check "recall setup: one order delivered" ($o.order.status -eq "COMPLETED")
$o = Wait-Order $recTransit { param($o) (Has-Step $o "ReceiveTask_AwaitDelivery") -and $o.order.transactionId }
Check "recall setup: one order paid and on its way (code used)" ((Has-Step $o "ReceiveTask_AwaitDelivery") -and (Get-Code $codeRecall).redemptions -eq 1)
$o = Wait-Order $recHeld { param($o) Has-Step $o "UserTask_ApproveOrder" }
Wait-Order $recOther { param($o) Has-Step $o "UserTask_ApproveOrder" } | Out-Null
Check "recall setup: one order waiting for approval holds 3 units (shelf 10 -> 4)" ((Has-Step $o "UserTask_ApproveOrder") -and (Get-Product $skuX).stock -eq 4)

Check "400 for a recall without a reason" ((Get-StatusCode POST "$BaseUrl/inventory/$skuX/recall" '{"reason":" "}') -eq 400)
Check "404 when recalling an unknown product" ((Get-StatusCode POST "$BaseUrl/inventory/NOPE-$suffix/recall" '{"reason":"e2e"}') -eq 404)
$recall = Post-Json "/inventory/$skuX/recall" @{ reason = "E2E: battery may overheat" }
Check "recall accepted ($($recall.recallId))" ($recall.recallId -and $recall.status -eq "IN_PROGRESS")
Check "409 when recalling the same product again" ((Get-StatusCode POST "$BaseUrl/inventory/$skuX/recall" '{"reason":"again"}') -eq 409)
Check "400 for a new order with the recalled product" ((Get-StatusCode POST "$BaseUrl/orders" (@{ customerEmail = $email; amount = 40; items = @(@{ sku = $skuX; quantity = 1 }) } | ConvertTo-Json -Depth 5)) -eq 400)

$r = Wait-Recall $recall.recallId { param($r) $r.status -eq "COMPLETED" -and @($r.stoppedOrders).Count -ge 2 -and @($r.notices).Count -ge 1 }
Check "recall-process completed" ($r.status -eq "COMPLETED")
Check "signal stopped both running orders with the SKU" ((@($r.stoppedOrders) -contains $recTransit) -and (@($r.stoppedOrders) -contains $recHeld))
$o = Wait-Order $recTransit { param($o) $o.order.status -eq "CANCELLED" -and $o.order.refundId }
Check "order on its way: CANCELLED, refunded, recalledSku set" ($o.order.status -eq "CANCELLED" -and $o.order.refundId -and $o.order.recalledSku -eq $skuX -and $o.order.lastNotification -eq "ORDER_RECALLED")
Check "its promo code was given back" ((Get-Code $codeRecall).redemptions -eq 0)
$o = Wait-Order $recHeld { param($o) $o.order.status -eq "CANCELLED" -and $o.reservations[0].status -eq "RELEASED" }
Check "order waiting for approval: CANCELLED, stock released" ($o.order.status -eq "CANCELLED" -and $o.reservations[0].status -eq "RELEASED")
$p = Get-Product $skuX
Check "recalled units go to quarantine, not the shelf (4 shelf + 3 released = 7)" ($p.status -eq "RECALLED" -and $p.stock -eq 0 -and $p.quarantined -eq 7 -and $r.quarantinedUnits -eq 4)
$o = Get-Order $recOther
Check "order without the SKU kept running (non-interrupting check)" ((Has-Step $o "UserTask_ApproveOrder") -and -not $o.order.recalledSku)

$notice = @($r.notices | Where-Object { $_.orderId -eq $recDelivered })[0]
Check "delivered customer got a recall notice with a free return" ($notice -and $notice.returnId -and $r.deliveredOrders -eq 1)
$ret = Wait-Return $notice.returnId { param($x) $x.return.status -eq "AWAITING_ITEM" }
Check "free return is waiting for the parcel (reason PRODUCT_RECALL)" ($ret.return.status -eq "AWAITING_ITEM" -and $ret.return.reason -eq "PRODUCT_RECALL")
Receive-AndInspect $notice.returnId $true "AS_NEW" "e2e recall"
$ret = Wait-Return $notice.returnId { param($x) $x.return.status -eq "REFUNDED" }
$p = Get-Product $skuX
Check "recall return refunded in full; units quarantined, not resold (7 -> 9)" ($ret.return.status -eq "REFUNDED" -and [double]$ret.return.refundAmount -eq 40 -and $p.stock -eq 0 -and $p.quarantined -eq 9)
Check "409 when restocking a recalled product" ((Get-StatusCode POST "$BaseUrl/inventory/$skuX/restock") -eq 409)
Check "409 when putting stock back on a recalled product" ((Get-StatusCode PUT "$BaseUrl/inventory/$skuX" (@{ name = "x"; stock = 5; reorderLevel = 0; reorderQuantity = 0 } | ConvertTo-Json)) -eq 409)
Post-Action $recOther "cancel" # tidy up: not part of the recall

Write-Host "`n14. Dashboard totals count every order in the database, not just the latest 200"
$stats = Invoke-RestMethod -Uri "$BaseUrl/orders/stats" -Headers $auth
$listed = @(Invoke-RestMethod -Uri "$BaseUrl/orders?limit=200" -Headers $auth).Count
Check "stats add up: $($stats.total) = $($stats.running) running + $($stats.completed) completed + $($stats.failed) not completed" ($stats.total -eq ($stats.running + $stats.completed + $stats.failed) -and $stats.total -ge $listed)
Check "stats include this run's orders (completed >= 1, revenue > 0)" ($stats.completed -ge 1 -and [double]$stats.revenue -gt 0)

Write-Host "`n15. Subscriptions (timer loop, call activity into order-process, skip/pause/resume/cancel by message)"
function Get-Sub($id) { Invoke-RestMethod -Uri "$BaseUrl/subscriptions/$id" -Headers $auth }
function Wait-Sub($id, [scriptblock]$condition, [int]$seconds = $TimeoutSeconds) {
  $deadline = (Get-Date).AddSeconds($seconds)
  do {
    try { $s = Get-Sub $id; if (& $condition $s) { return $s } } catch { }
    Start-Sleep -Milliseconds 1000
  } while ((Get-Date) -lt $deadline)
  return $s
}
function To-Utc($value) { if ($value -is [DateTime]) { $value.ToUniversalTime() } else { [DateTimeOffset]::Parse($value).UtcDateTime } }
function Post-Sub($id, $action) { Invoke-RestMethod -Method Post -Uri "$BaseUrl/subscriptions/$id/$action" -Headers $auth | Out-Null }
# Waits until the subscription's order is at the delivery step, then confirms its delivery
function Deliver-SubOrder($orderId) {
  Wait-Order $orderId { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
  Post-Action $orderId "delivery-confirmed"
}

$skuS = "E2E-S-$suffix"
Save-Product $skuS "E2E subscription product" 10 0 0 | Out-Null
$subBody = @{ customerEmail = $email; amount = 30; items = @(@{ sku = $skuS; quantity = 1 }); interval = "PT30S"; deliveries = 2 }

Check "400 for an interval under 30 seconds" ((Get-StatusCode POST "$BaseUrl/subscriptions" (@{ customerEmail = $email; amount = 30; items = @(@{ sku = $skuS; quantity = 1 }); interval = "PT5S" } | ConvertTo-Json -Depth 5)) -eq 400)
Check "400 for an interval that isn't an ISO duration" ((Get-StatusCode POST "$BaseUrl/subscriptions" (@{ customerEmail = $email; amount = 30; items = @(@{ sku = $skuS; quantity = 1 }); interval = "weekly" } | ConvertTo-Json -Depth 5)) -eq 400)
Check "400 for a subscription to a recalled product" ((Get-StatusCode POST "$BaseUrl/subscriptions" (@{ customerEmail = $email; amount = 30; items = @(@{ sku = $skuX; quantity = 1 }); interval = "P7D" } | ConvertTo-Json -Depth 5)) -eq 400)
Check "404 for an unknown subscription" ((Get-StatusCode GET "$BaseUrl/subscriptions/SUB-NOPE-$suffix") -eq 404)

$subA = (Post-Json "/subscriptions" $subBody).subscriptionId
# counted a moment before "Register order" has saved the order: wait for both
$s = Wait-Sub $subA { param($s) $s.ordersPlaced -eq 1 -and @($s.orders).Count -eq 1 }
Check "subscription $subA placed its first order right away ($subA-1)" ($s.status -eq "ACTIVE" -and @($s.orders).Count -eq 1 -and $s.orders[0].orderId -eq "$subA-1")
$o = Get-Order "$subA-1"
Check "the order came from the subscription (source=subscription)" ($o.order.source -eq "subscription")
Deliver-SubOrder "$subA-1"
$s = Wait-Sub $subA { param($s) $s.ordersDelivered -eq 1 }
Check "first order delivered and counted; next order planned" ($s.ordersDelivered -eq 1 -and $s.nextDeliveryAt)
$s = Wait-Sub $subA { param($s) $s.ordersPlaced -eq 2 } 90
Check "timer placed the second order ($subA-2)" ($s.ordersPlaced -eq 2)
Deliver-SubOrder "$subA-2"
$s = Wait-Sub $subA { param($s) $s.status -eq "COMPLETED" }
Check "after the last order the subscription is COMPLETED (2 of 2 delivered)" ($s.status -eq "COMPLETED" -and $s.ordersDelivered -eq 2 -and $s.endedAt -and -not $s.nextDeliveryAt)
Check "each order used stock (10 -> 8)" ((Get-Product $skuS).stock -eq 8)
Check "409 when pausing a completed subscription" ((Get-StatusCode POST "$BaseUrl/subscriptions/$subA/pause") -eq 409)

$subB = (Post-Json "/subscriptions" @{ customerEmail = $email; amount = 30; items = @(@{ sku = $skuS; quantity = 1 }); interval = "P7D" }).subscriptionId
Wait-Sub $subB { param($s) $s.ordersPlaced -eq 1 } | Out-Null
Deliver-SubOrder "$subB-1"
$s = Wait-Sub $subB { param($s) $s.ordersDelivered -eq 1 }
$planned = To-Utc $s.nextDeliveryAt
Check "weekly subscription $subB waits for its next order" ($s.status -eq "ACTIVE" -and $s.ordersDelivered -eq 1 -and $s.maxDeliveries -eq $null)
Check "409 when resuming an active subscription" ((Get-StatusCode POST "$BaseUrl/subscriptions/$subB/resume") -eq 409)
Post-Sub $subB "skip"
$s = Wait-Sub $subB { param($s) -not $s.pendingAction }
Check "skip moved the next order one week later" (((To-Utc $s.nextDeliveryAt) - $planned).TotalDays -eq 7)
Post-Sub $subB "pause"
$s = Wait-Sub $subB { param($s) $s.status -eq "PAUSED" -and -not $s.pendingAction }
Check "pause -> PAUSED, no next order date" ($s.status -eq "PAUSED" -and -not $s.nextDeliveryAt)
Check "409 when skipping a paused subscription" ((Get-StatusCode POST "$BaseUrl/subscriptions/$subB/skip") -eq 409)
Post-Sub $subB "resume"
$s = Wait-Sub $subB { param($s) $s.status -eq "ACTIVE" -and -not $s.pendingAction }
$inDays = ((To-Utc $s.nextDeliveryAt) - (Get-Date).ToUniversalTime()).TotalDays
Check "resume -> ACTIVE, next order one week from now" ($s.status -eq "ACTIVE" -and $inDays -gt 6.9 -and $inDays -le 7)
Post-Sub $subB "cancel"
$s = Wait-Sub $subB { param($s) $s.status -eq "CANCELLED" }
Check "cancel -> CANCELLED, one order placed in total" ($s.status -eq "CANCELLED" -and $s.ordersPlaced -eq 1 -and $s.endedAt)

Write-Host "`n16. Gift cards (pay partly or fully; compensation gives the balance back; returns credit it)"
function Get-Card($code) { Invoke-RestMethod -Uri "$BaseUrl/gift-cards/$code" -Headers $auth }
function New-Card($amount) { (Post-Json "/gift-cards" @{ amount = $amount; recipientEmail = $email }).code }
$skuG = "E2E-G-$suffix"
Save-Product $skuG "E2E gift card product" 10 0 0 | Out-Null
$gItem = @(@{ sku = $skuG; quantity = 1 })

Check "400 for a gift card worth less than 1 EUR" ((Get-StatusCode POST "$BaseUrl/gift-cards" '{"amount":0.5}') -eq 400)
Check "404 for an unknown gift card" ((Get-StatusCode GET "$BaseUrl/gift-cards/GC-NOPE-$suffix") -eq 404)
Check "400 for an order with an unknown gift card" ((Get-StatusCode POST "$BaseUrl/orders" (@{ customerEmail = $email; amount = 20; items = $gItem; giftCardCode = "GC-NOPE-$suffix" } | ConvertTo-Json -Depth 5)) -eq 400)

$cardPart = New-Card 30
$c = Get-Card $cardPart
Check "gift card issued ($cardPart, 30 EUR)" ($cardPart -match '^GC-[A-Z2-9]{4}-[A-Z2-9]{4}$' -and [double]$c.balance -eq 30)
$gPart = New-Order @{ customerEmail = $email; amount = 80; items = $gItem; giftCardCode = $cardPart.ToLower() }
$o = Wait-Order $gPart { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" }
Check "80 EUR order: 30 from the gift card, 50 charged to the card" ([double]$o.order.giftCardAmount -eq 30 -and $o.order.giftCardCode -eq $cardPart -and $o.order.transactionId)
Check "gift card is empty now" ([double](Get-Card $cardPart).balance -eq 0)
Check "400 for a new order with the empty gift card" ((Get-StatusCode POST "$BaseUrl/orders" (@{ customerEmail = $email; amount = 20; items = $gItem; giftCardCode = $cardPart } | ConvertTo-Json -Depth 5)) -eq 400)

$cardFull = New-Card 100
$gFull = New-Order @{ customerEmail = $email; amount = 40; items = $gItem; paymentMethod = "DECLINED-CARD"; giftCardCode = $cardFull }
$o = Wait-Order $gFull { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" }
Check "gift card paid all 40 EUR: no card charge (the declined card was never tried)" ((Has-Step $o "ReceiveTask_AwaitDelivery") -and [double]$o.order.giftCardAmount -eq 40 -and -not $o.order.transactionId)
Check "60 EUR left on the gift card" ([double](Get-Card $cardFull).balance -eq 60)
Post-Action $gFull "cancel"
$o = Wait-Order $gFull { param($o) $o.order.status -eq "CANCELLED" }
$c = Get-Card $cardFull
Check "cancel gives the 40 EUR back (compensation), nothing to refund" ($o.order.status -eq "CANCELLED" -and [double]$c.balance -eq 100 -and -not $o.order.refundId -and @($c.entries | Where-Object { $_.kind -eq "RESTORED" }).Count -eq 1)

$cardDeclined = New-Card 20
$gDeclined = New-Order @{ customerEmail = $email; amount = 70; items = $gItem; paymentMethod = "DECLINED-CARD"; giftCardCode = $cardDeclined }
$o = Wait-Order $gDeclined { param($o) $o.order.status -eq "PAYMENT_FAILED" }
Check "card declined for the rest: PAYMENT_FAILED and the 20 EUR is back on the gift card" ($o.order.status -eq "PAYMENT_FAILED" -and [double](Get-Card $cardDeclined).balance -eq 20)

Post-Action $gPart "delivery-confirmed"
Wait-Order $gPart { param($o) $o.order.status -eq "COMPLETED" } | Out-Null
$gReturn = Request-Return $gPart "CHANGED_MIND"
Receive-AndInspect $gReturn $true "AS_NEW" "e2e gift card"
$ret = Wait-Return $gReturn { param($x) $x.return.status -eq "REFUNDED" }
Check "return refunds 80 EUR: 30 back on the gift card, 50 to the card" ($ret.return.status -eq "REFUNDED" -and [double]$ret.return.refundAmount -eq 80 -and [double]$ret.return.giftCardRefund -eq 30)
Check "gift card balance is 30 again" ([double](Get-Card $cardPart).balance -eq 30)

Write-Host "`n17. Back-orders (wait for the restock with a deadline; restock-process wakes the waiting orders)"
$skuW = "E2E-W-$suffix"; $skuH = "E2E-H-$suffix"
Save-Product $skuW "E2E back-order product (supplier sends 5)" 0 0 5 | Out-Null
Save-Product $skuH "E2E product in stock" 10 0 0 | Out-Null

$bo1 = New-Order @{ customerEmail = $email; amount = 40; items = @(@{ sku = $skuH; quantity = 1 }, @{ sku = $skuW; quantity = 2 }) }
$o = Wait-Order $bo1 { param($o) (Has-Step $o "Gateway_WaitForStock") -and $o.order.lastNotification -eq "ORDER_BACKORDERED" }
$untilDays = ((To-Utc $o.order.backorderUntil) - (Get-Date).ToUniversalTime()).TotalDays
Check "out-of-stock item: order waits for the restock instead of being cancelled" ((Has-Step $o "Gateway_WaitForStock") -and $o.order.status -eq "RECEIVED" -and @($o.order.backorderSkus) -contains $skuW)
Check "customer told; deadline set ($($o.order.backorderUntil))" ($o.order.lastNotification -eq "ORDER_BACKORDERED" -and $untilDays -gt 0)
Check "the item in stock stays held while waiting (10 -> 9)" ((Get-Product $skuH).stock -eq 9)
Check "the back-order started a restock" ((Get-Product $skuW).restockRequested)

$bo2 = New-Order @{ customerEmail = $email; amount = 40; items = @(@{ sku = $skuW; quantity = 50 }) }
$o2 = Wait-Order $bo2 { param($o) (Has-Step $o "Gateway_WaitForStock") -and $o.order.lastNotification -eq "ORDER_BACKORDERED" }
$bo2Until = $o2.order.backorderUntil
$bo3 = New-Order @{ customerEmail = $email; amount = 40; items = @(@{ sku = $skuH; quantity = 1 }, @{ sku = $skuW; quantity = 1 }) }
Wait-Order $bo3 { param($o) Has-Step $o "Gateway_WaitForStock" } | Out-Null
Post-Action $bo3 "cancel"
$o = Wait-Order $bo3 { param($o) $o.order.status -eq "CANCELLED" -and $o.reservations[0].status -eq "RELEASED" }
Check "cancel while waiting: CANCELLED, held stock back (9)" ($o.order.status -eq "CANCELLED" -and @($o.order.backorderSkus).Count -eq 0 -and (Get-Product $skuH).stock -eq 9)

$o = Wait-Order $bo1 { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" }
Check "delivery arrived: StockArrived woke the order, it reserved and shipped" ((Has-Step $o "ReceiveTask_AwaitDelivery") -and @($o.order.backorderSkus).Count -eq 0 -and @($o.reservations | Where-Object { $_.sku -eq $skuW -and $_.status -eq "COMMITTED" }).Count -eq 1)
$bo2Updated = $o2.order.updatedAt
$o2 = Wait-Order $bo2 { param($o) (Has-Step $o "Gateway_WaitForStock") -and $o.order.updatedAt -ne $bo2Updated -and @($o.order.backorderSkus) -contains $skuW }
Check "50 wanted, 5 delivered: woken, still short, waits again with the same deadline" ((Has-Step $o2 "Gateway_WaitForStock") -and $o2.order.backorderUntil -eq $bo2Until -and @($o2.order.backorderSkus) -contains $skuW)
Post-Action $bo2 "cancel"
Wait-Order $bo2 { param($o) $o.order.status -eq "CANCELLED" } | Out-Null

$bo4 = $null
if ($BackorderGiveUpSeconds -gt 0) {
  $bo4 = New-Order @{ customerEmail = $email; amount = 40; items = @(@{ sku = $skuH; quantity = 1 }, @{ sku = $skuW; quantity = 500 }) }
  Wait-Order $bo4 { param($o) Has-Step $o "Gateway_WaitForStock" } | Out-Null
  $before = (Get-Product $skuH).stock
  Write-Host "  waiting $($BackorderGiveUpSeconds + 10) s for the back-order deadline..."
  Start-Sleep -Seconds ($BackorderGiveUpSeconds + 10)
  $o = Wait-Order $bo4 { param($o) $o.order.status -eq "CANCELLED_NO_STOCK" }
  Check "deadline passed: CANCELLED_NO_STOCK, held stock back" ($o.order.status -eq "CANCELLED_NO_STOCK" -and (Get-Product $skuH).stock -eq $before + 1)
}

Write-Host "`n18. Supplier quotes (parallel multi-instance with a completion condition, quote deadline, DMN: speed or price)"
function Get-Rfqs($sku) { @(Invoke-RestMethod -Uri "$BaseUrl/quotes?sku=$sku" -Headers $auth) }
function Wait-Rfq($sku, [scriptblock]$condition, [int]$seconds = $TimeoutSeconds) {
  $deadline = (Get-Date).AddSeconds($seconds)
  do { $r = Get-Rfqs $sku | Select-Object -First 1; if ($r -and (& $condition $r)) { return $r }; Start-Sleep -Milliseconds 1000 } while ((Get-Date) -lt $deadline)
  return $r
}
function Quote-Of($r, $supplier) { $r.quotes | Where-Object { $_.supplier -eq $supplier } }
$skuQ = "E2E-Q-$suffix"; $skuQW = "E2E-QW-$suffix"
Save-Product $skuQ "E2E quotes product" 5 2 10 | Out-Null
Save-Product $skuQW "E2E quotes back-order product" 0 0 5 | Out-Null

Check "restock started" ((Get-StatusCode POST "$BaseUrl/inventory/$skuQ/restock") -eq 202)
$r = Wait-Rfq $skuQ { param($r) $r.status -eq "ORDERED" }
Check "all three suppliers asked, 2 quotes were enough (Cargo not waited for)" (@($r.quotes).Count -eq 3 -and @($r.quotes | Where-Object { $_.status -in @("ACCEPTED", "NOT_CHOSEN") }).Count -eq 2 -and (Quote-Of $r "CARGO").status -eq "NO_ANSWER")
Check "nobody waits: the DMN says cheapest, ACME got $($r.purchaseOrderId)" ($r.strategy -eq "CHEAPEST" -and $r.chosenSupplier -eq "ACME" -and $r.purchaseOrderId)
$r = Wait-Rfq $skuQ { param($r) (Quote-Of $r "CARGO").status -eq "LATE" } 20
Check "Cargo answered after the quotes were collected: kept as LATE, not used" ((Quote-Of $r "CARGO").status -eq "LATE" -and $r.chosenSupplier -eq "ACME")
Check "409 when a supplier answers twice" ((Get-StatusCode POST "$BaseUrl/quotes/$($r.rfqId)/ACME" '{"unitPrice":1,"leadTimeSeconds":5}') -eq 409)
Check "404 for an unknown request for quotes" ((Get-StatusCode POST "$BaseUrl/quotes/RFQ-NOPE-$suffix/ACME" '{"unitPrice":1,"leadTimeSeconds":5}') -eq 404)
Check "400 for a quote without a price" ((Get-StatusCode POST "$BaseUrl/quotes/$($r.rfqId)/ACME" '{"unitPrice":0,"leadTimeSeconds":5}') -eq 400)

$qOrder = New-Order @{ customerEmail = $email; amount = 40; items = @(@{ sku = $skuQW; quantity = 1 }) }
$r = Wait-Rfq $skuQW { param($r) $r.status -eq "ORDERED" }
Check "a customer waits: the DMN says fastest, Bolt got the order" ($r.strategy -eq "FASTEST" -and $r.chosenSupplier -eq "BOLT")
$o = Wait-Order $qOrder { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" }
Check "Bolt's fast delivery woke the back-order and it shipped" (Has-Step $o "ReceiveTask_AwaitDelivery")
$p = Wait-Product $skuQ { param($p) $p.stock -ge 15 }
Check "ACME delivered: stock 5 -> 15" ($p.stock -eq 15)

Write-Host "`n19. Approval deadlines (candidate group, due date, non-interrupting timers: reminder cycle and hand-over)"
function Approve-Order($orderId, $comment) {
  $deadline = (Get-Date).AddSeconds(20)
  do {  # the task search can lag a moment behind the engine (409 until then)
    try {
      Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders/$orderId/approval" -Headers $auth -ContentType "application/json" `
        -Body (@{ approved = $true; comment = $comment } | ConvertTo-Json) | Out-Null
      return $true
    } catch { Start-Sleep -Seconds 1 }
  } until ((Get-Date) -gt $deadline)
  return $false
}
$apOrder = New-Order @{ customerEmail = $email; amount = 5000; items = $item }
$o = Wait-Order $apOrder { param($o) (Has-Step $o "UserTask_ApproveOrder") -and $o.order.approvalDueAt }
Check "approval opened for the group 'approvers', due $($o.order.approvalDueAt) (execution listener)" ((Has-Step $o "UserTask_ApproveOrder") -and $o.order.approvalGroup -eq "approvers" -and $o.order.approvalDueAt)
if ($ApprovalEscalationSeconds -gt 0) {
  Write-Host "  waiting up to $($ApprovalEscalationSeconds + 30) s for the hand-over..."
  $savedTimeout = $TimeoutSeconds; $TimeoutSeconds = $ApprovalEscalationSeconds + 30
  $o = Wait-Order $apOrder { param($o) $o.order.approvalEscalatedAt }
  $TimeoutSeconds = $savedTimeout
  Check "not decided in time: handed over to 'managers' after $($o.order.approvalReminders) reminder(s), task still open" ($o.order.approvalGroup -eq "managers" -and $o.order.approvalReminders -ge 1 -and (Has-Step $o "UserTask_ApproveOrder"))
  Check "a manager approves the same task" (Approve-Order $apOrder "approved by a manager (e2e)")
} else {
  Check "approved before the deadline" (Approve-Order $apOrder "approved in time (e2e)")
}
$o = Wait-Order $apOrder { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" }
Check "approved order ships; the approval timers ended with the task" ((Has-Step $o "ReceiveTask_AwaitDelivery") -and -not (Has-Step $o "Task_RemindApprovers") -and -not (Has-Step $o "Task_EscalateApproval"))
if ($ApprovalEscalationSeconds -le 0) {
  Check "no hand-over when decided in time" (-not $o.order.approvalEscalatedAt)
}

Write-Host "`n20. Fraud checks (inclusive gateway: only the checks that apply run; terminate end event; DMN)"
function Fraud-Check($o, $name) { @($o.order.fraudChecks | Where-Object { $_.check -eq $name }) | Select-Object -First 1 }
$fr = Get-Random -Maximum 99999999
$frNone  = New-Order @{ customerEmail = "vip-fr$fr@example.com"; customerTier = "VIP"; amount = 100; items = $item }
$frFlag  = New-Order @{ customerEmail = "sam$fr@mailinator.com"; amount = 100; items = $item }
$frBlock = New-Order @{ customerEmail = "sam$fr@blocked.test"; amount = 800; items = $item }
$frFast  = @(1..5 | ForEach-Object { New-Order @{ customerEmail = "fast$fr@yopmail.com"; amount = 20; items = $item } })
$frTwo   = New-Order @{ customerEmail = "fast$fr@yopmail.com"; amount = 600; items = $item }

$o = Wait-Order $frNone { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" }
Check "small VIP order: no check applies (default flow), it ships" ((Has-Step $o "ReceiveTask_AwaitDelivery") -and @($o.order.fraudChecks).Count -eq 0)
$o = Wait-Order $frFlag { param($o) Has-Step $o "UserTask_ApproveOrder" }
$c = Fraud-Check $o "EMAIL"
Check "disposable address: only the e-mail check ran, one red flag -> approval even for 100 EUR" ((Has-Step $o "UserTask_ApproveOrder") -and @($o.order.fraudChecks).Count -eq 1 -and $c.flagged -and -not $c.blocked)
$o = Wait-Order $frBlock { param($o) $o.order.status -eq "REJECTED" }
$c = Fraud-Check $o "EMAIL"
Check "blocklisted domain: blocked (terminate end event), customer told" ($o.order.status -eq "REJECTED" -and $o.order.lastNotification -eq "ORDER_BLOCKED" -and $c.blocked)
Check "blocked order: stock reservation released (compensation)" (@($o.reservations).Count -gt 0 -and @($o.reservations | Where-Object { $_.status -ne "RELEASED" }).Count -eq 0)
$o = Wait-Order $frTwo { param($o) $o.order.status -eq "REJECTED" }
Check "5 other orders from a disposable address: velocity + e-mail = two red flags -> blocked" ($o.order.status -eq "REJECTED" -and (Fraud-Check $o "VELOCITY").flagged -and (Fraud-Check $o "EMAIL").flagged)
# Clean up: the flagged small orders wait for approval; cancel them
@($frFlag) + $frFast | ForEach-Object { try { Post-Action $_ "cancel" } catch { } }

Write-Host "`n21. Four-eyes approval (sequential multi-instance user task; a task listener refuses the same person twice)"
function Post-Decision($orderId, $body) {
  try {
    Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders/$orderId/approval" -Headers $auth -ContentType "application/json" `
      -Body ($body | ConvertTo-Json) | Out-Null
    return @{ code = 202; detail = "" }
  } catch {
    $body = "$($_.ErrorDetails.Message)"
    if (-not $body) {  # Windows PowerShell 5.1 often leaves ErrorDetails empty: read the response body
      try { $body = (New-Object IO.StreamReader($_.Exception.Response.GetResponseStream())).ReadToEnd() } catch { }
    }
    $detail = ""; try { $detail = ($body | ConvertFrom-Json).detail } catch { }
    return @{ code = [int]$_.Exception.Response.StatusCode; detail = "$detail" }
  }
}
# Retries until the answer matches (the task search lags a moment behind the engine: 409 "not waiting" until then)
function Wait-Decision($orderId, $body, [scriptblock]$expected) {
  $deadline = (Get-Date).AddSeconds(20)
  do { $r = Post-Decision $orderId $body; if (& $expected $r) { return $r }; Start-Sleep -Seconds 1 } until ((Get-Date) -gt $deadline)
  return $r
}
$fe = New-Order @{ customerEmail = "big-$(Get-Random -Maximum 99999999)@example.com"; amount = 12000; items = $item }
$o = Wait-Order $fe { param($o) (Has-Step $o "UserTask_ApproveOrder") -and $o.order.approvalsNeeded -gt 0 }
Check "12,000 EUR: two approval rounds (four-eyes rule)" ($o.order.approvalsNeeded -eq 2)
$r = Wait-Decision $fe @{ approved = $true } { param($r) $r.detail -like "*Four-eyes*" }
Check "deciding without a name: 409, the task listener needs to know who decides" ($r.code -eq 409 -and $r.detail -like "*give your name*")
$r = Wait-Decision $fe @{ approved = $true; approver = "Anna E2E" } { param($r) $r.code -eq 202 }
Check "first approval by Anna accepted" ($r.code -eq 202)
$r = Post-Decision $fe @{ approved = $true; approver = "Anna E2E" }  # at once, while the next round opens
Check "deciding again at once: 409 (never a 502 from a task that just closed)" ($r.code -eq 409) "got $($r.code): $($r.detail)"
$o = Wait-Order $fe { param($o) $o.order.approvalDecidedBy.'1' -eq "Anna E2E" -and (Has-Step $o "UserTask_ApproveOrder") }
Check "round 2 is open, Anna recorded for round 1" ($o.order.approvalDecidedBy.'1' -eq "Anna E2E" -and (Has-Step $o "UserTask_ApproveOrder") -and -not $o.order.transactionId)
$r = Wait-Decision $fe @{ approved = $true; approver = "anna e2e" } { param($r) $r.detail -like "*four-eyes rule*" }
Check "Anna again (any case): 409, denied by the task listener" ($r.code -eq 409 -and $r.detail -like "*already decided round 1*")
$r = Wait-Decision $fe @{ approved = $true; approver = "Bob E2E" } { param($r) $r.code -eq 202 }
Check "second approval by Bob accepted" ($r.code -eq 202)
$o = Wait-Order $fe { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" }
Check "both approved: paid and shipping, decided by Anna and Bob" ((Has-Step $o "ReceiveTask_AwaitDelivery") -and $o.order.transactionId -and $o.order.approvalDecidedBy.'2' -eq "Bob E2E")
$feNo = New-Order @{ customerEmail = "big-$(Get-Random -Maximum 99999999)@example.com"; amount = 15000; items = $item }
$r = Wait-Decision $feNo @{ approved = $false; approver = "Anna E2E"; comment = "too risky" } { param($r) $r.code -eq 202 }
$o = Wait-Order $feNo { param($o) $o.order.status -eq "REJECTED" }
Check "rejected in round 1: no second round (completion condition), order rejected" ($r.code -eq 202 -and $o.order.status -eq "REJECTED" -and -not $o.order.approvalDecidedBy.'2')

Write-Host "`n22. Stock report (timer start event every 5 minutes; a second start event by message for 'Run report now')"
$srSku = "E2E-SR-$(Get-Random -Maximum 99999999)"
Save-Product $srSku "E2E empty shelf (stock report)" 0 2 0 | Out-Null  # out of stock, discontinued: no restock starts
$srBefore = Invoke-RestMethod -Uri "$BaseUrl/stock-reports" -Headers $auth
Check "schedule comes from the timer start event (R/PT5M)" ($srBefore.schedule -eq "R/PT5M")
$srKnown = @($srBefore.reports | ForEach-Object { $_.reportId })
$srRun = Post-Json "/stock-reports" @{}
Check "Run report now: message published (no correlation key)" ($srRun.messageKey -gt 0)
$deadline = (Get-Date).AddSeconds($TimeoutSeconds); $srNew = $null
do {
  $srNew = @((Invoke-RestMethod -Uri "$BaseUrl/stock-reports" -Headers $auth).reports |
    Where-Object { $_.reportId -notin $srKnown -and $_.trigger -eq "request" -and $_.notifiedAt }) | Select-Object -First 1
  if (-not $srNew) { Start-Sleep -Seconds 1 }
} until ($srNew -or (Get-Date) -gt $deadline)
Check "a new report, started by the message start event and sent to purchasing" ($null -ne $srNew -and $srNew.requestedBy -eq "api")
$srLine = @($srNew.lines | Where-Object { $_.sku -eq $srSku }) | Select-Object -First 1
Check "the empty product is listed as out of stock" ($srLine.kind -eq "OUT_OF_STOCK" -and $srLine.text -like "*discontinued*")
$srScheduled = @((Invoke-RestMethod -Uri "$BaseUrl/stock-reports" -Headers $auth).reports | Where-Object { $_.trigger -eq "schedule" })
if ($srScheduled.Count -gt 0) {
  Write-Host "  info  the timer started $($srScheduled.Count) of the last 10 reports by itself"
} else {
  Write-Host "  info  no scheduled report yet: the timer fires 5 minutes after the process is deployed"
}

Write-Host "`n23. Change the delivery address (non-interrupting message event subprocess; refused once the parcel is with the carrier)"
function Post-Address($orderId, $address) {
  try {
    Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders/$orderId/address" -Headers $auth -ContentType "application/json" `
      -Body (@{ address = $address } | ConvertTo-Json) | Out-Null
    return @{ code = 202; detail = "" }
  } catch {
    $body = "$($_.ErrorDetails.Message)"
    if (-not $body) { try { $body = (New-Object IO.StreamReader($_.Exception.Response.GetResponseStream())).ReadToEnd() } catch { } }
    $detail = ""; try { $detail = ($body | ConvertFrom-Json).detail } catch { }
    return @{ code = [int]$_.Exception.Response.StatusCode; detail = "$detail" }
  }
}
$ad = New-Order @{ customerEmail = "addr-$(Get-Random -Maximum 99999999)@example.com"; amount = 2500; items = $item
  shippingAddress = "Old Street 1, 10115 Berlin" }
$o = Wait-Order $ad { param($o) (Has-Step $o "UserTask_ApproveOrder") -and $o.order.shippingAddress }
Check "order stores its shipping address" ($o.order.shippingAddress -eq "Old Street 1, 10115 Berlin")
$r = Post-Address $ad "New Road 5, 20095 Hamburg"
$o = Wait-Order $ad { param($o) $o.order.shippingAddress -eq "New Road 5, 20095 Hamburg" }
Check "change while waiting for approval: applied, the order carries on" ($r.code -eq 202 -and $o.order.shippingAddress -eq "New Road 5, 20095 Hamburg" -and (Has-Step $o "UserTask_ApproveOrder") -and $o.order.addressChanges -eq 1)
$r = Post-Address $ad "Final Lane 9, 80331 Munich"
$o = Wait-Order $ad { param($o) $o.order.shippingAddress -eq "Final Lane 9, 80331 Munich" }
Check "a second change: the event subprocess runs again" ($r.code -eq 202 -and $o.order.addressChanges -eq 2 -and $o.order.lastNotification -eq "ADDRESS_CHANGED")
Check "blank address: 400" ((Post-Address $ad " ").code -eq 400)
Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders/$ad/approval" -Headers $auth -ContentType "application/json" -Body '{"approved": true}' | Out-Null
$o = Wait-Order $ad { param($o) $o.order.trackingNumber }
Check "the parcel was handed over with the latest address" ($o.order.shippedTo -eq "Final Lane 9, 80331 Munich")
$r = Post-Address $ad "Too Late 1, Cologne"
Check "change after the hand-over: 409" ($r.code -eq 409 -and $r.detail -like "*already with the carrier*")
Check "unknown order: 404" ((Post-Address "ORD-NOPE-$(Get-Random)" "Somewhere 1").code -eq 404)

Write-Host "`n24. Support case (ad-hoc sub-process: the agent picks the steps; closing cancels what is still waiting)"
function Post-Support($path, $body) {
  try {
    $res = Invoke-RestMethod -Method Post -Uri "$BaseUrl$path" -Headers $auth -ContentType "application/json" `
      -Body ($body | ConvertTo-Json)
    return @{ code = 200; detail = ""; body = $res }
  } catch {
    $text = "$($_.ErrorDetails.Message)"
    if (-not $text) { try { $text = (New-Object IO.StreamReader($_.Exception.Response.GetResponseStream())).ReadToEnd() } catch { } }
    $detail = ""; try { $detail = ($text | ConvertFrom-Json).detail } catch { }
    return @{ code = [int]$_.Exception.Response.StatusCode; detail = "$detail"; body = $null }
  }
}
function Get-Case($caseId) { Invoke-RestMethod -Uri "$BaseUrl/support-cases/$caseId" -Headers $auth }
function Wait-Case($caseId, [scriptblock]$condition) {
  $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
  do {
    $c = Get-Case $caseId
    if (& $condition $c) { return $c }
    Start-Sleep -Milliseconds 700
  } while ((Get-Date) -lt $deadline)
  return $c
}
function Case-Step($c, $actionId) { $c.steps | Where-Object { $_.actionId -eq $actionId } | Select-Object -First 1 }
function Running($c, $elementId) { @($c.process.activeSteps | Where-Object { $_.elementId -eq $elementId }).Count -gt 0 }

$sc = New-Order @{ customerEmail = "support-$(Get-Random -Maximum 99999999)@example.com"; amount = 40; items = $item }
$o = Wait-Order $sc { param($o) $o.order.trackingNumber }
$r = Post-Support "/orders/$sc/support-cases" @{ topic = "LATE_DELIVERY"; description = "A week late and the box is dented" }
$case = $r.body.caseId
Check "case opened for a shipped order" ($r.code -eq 200 -and $case -like "CASE-*") "got $($r.code): $($r.detail)"
$c = Wait-Case $case { param($c) (Running $c "Task_CallCustomer") -and $c.case.lastNotification -eq "CASE_OPENED" }
Check "late delivery starts with a call back by itself (activeElementsCollection)" ((Running $c "AdHoc_HandleCase") -and (Running $c "Task_CallCustomer") -and $c.limits.callOpen)
Check "a second open case for the same order: 409" ((Post-Support "/orders/$sc/support-cases" @{ topic = "OTHER"; description = "Again" }).code -eq 409)

$r = Post-Support "/support-cases/$case/steps" @{ kind = "REFUND"; amount = 15 }
$refund = $r.body.actionId
$c = Wait-Case $case { param($c) (Case-Step $c $refund).status -eq "DONE" }
Check "refund of 15 EUR: the activity runs and books a refund" ($r.code -eq 200 -and (Case-Step $c $refund).result -like "RF-*" -and [double]$c.limits.refundable -eq 25)
$r = Post-Support "/support-cases/$case/steps" @{ kind = "REFUND"; amount = 30 }
Check "refund above what is left: 409" ($r.code -eq 409 -and $r.detail -like "*At most 25.00 EUR*") "got $($r.code): $($r.detail)"
Check "goodwill above 50 EUR per case: 409" ((Post-Support "/support-cases/$case/steps" @{ kind = "GIFT_CARD"; amount = 60 }).code -eq 409)
$r1 = Post-Support "/support-cases/$case/steps" @{ kind = "GIFT_CARD"; amount = 20 }
$r2 = Post-Support "/support-cases/$case/steps" @{ kind = "REPLACEMENT"; note = "Same item, new box" }
$c = Wait-Case $case { param($c) (Case-Step $c $r1.body.actionId).status -eq "DONE" -and (Case-Step $c $r2.body.actionId).status -eq "DONE" }
$card = (Case-Step $c $r1.body.actionId).result
Check "gift card and replacement run side by side" ($card -like "GC-*" -and (Case-Step $c $r2.body.actionId).result -like "RS-*")
Check "the goodwill gift card holds 20 EUR for the customer" ([double](Get-Card $card).balance -eq 20)
Check "a second call back while one waits: 409" ((Post-Support "/support-cases/$case/steps" @{ kind = "CALLBACK" }).code -eq 409)

$r = Post-Support "/support-cases/$case/call" @{ note = "Apologised; parcel was with a neighbour" }
$c = Wait-Case $case { param($c) -not (Running $c "Task_CallCustomer") -and -not $c.limits.callOpen }
Check "logging the call completes the user task; the case stays open" ($r.code -eq 200 -and (Running $c "AdHoc_HandleCase") -and $c.case.status -eq "OPEN")
Check "logging a call when none waits: 409" ((Post-Support "/support-cases/$case/call" @{ note = "x" }).code -eq 409)

$r = Post-Support "/support-cases/$case/steps" @{ kind = "CALLBACK" }
$call2 = $r.body.actionId
$c = Wait-Case $case { param($c) Running $c "Task_CallCustomer" }
Check "the same activity can run again: a new call back" ($r.code -eq 200 -and (Running $c "Task_CallCustomer"))
Check "closing without a resolution: 409" ((Post-Support "/support-cases/$case/steps" @{ kind = "CLOSE" }).code -eq 409)
$r = Post-Support "/support-cases/$case/steps" @{ kind = "CLOSE"; note = "Refunded 15 EUR, gift card and replacement sent" }
$c = Wait-Case $case { param($c) $c.case.status -eq "CLOSED" -and $c.process.state -eq "COMPLETED" -and $c.case.lastNotification -eq "CASE_CLOSED" }
Check "closing completes the sub-process and the case (completion condition)" ($c.case.status -eq "CLOSED" -and $c.process.state -eq "COMPLETED" -and $c.case.resolution -like "Refunded 15 EUR*")
Check "the call back still waiting was cancelled (cancelRemainingInstances)" ((Case-Step $c $call2).status -eq "CANCELLED")
Check "no steps after closing: 409" ((Post-Support "/support-cases/$case/steps" @{ kind = "GIFT_CARD"; amount = 1 }).code -eq 409)
Check "unknown step kind: 400" ((Post-Support "/support-cases/$case/steps" @{ kind = "SHOUT" }).code -eq 400)
Check "unknown case: 404" ((Get-StatusCode "GET" "$BaseUrl/support-cases/CASE-NOPE") -eq 404)
$r = Post-Support "/orders/$sc/support-cases" @{ topic = "BILLING"; description = "Invoice question" }
$c = Wait-Case $r.body.caseId { param($c) Running $c "AdHoc_HandleCase" }
Check "after closing, a new case can be opened; it starts with no steps" ($r.code -eq 200 -and -not (Running $c "Task_CallCustomer") -and [double]$c.limits.refundable -eq 25)
Post-Support "/support-cases/$($r.body.caseId)/steps" @{ kind = "CLOSE"; note = "Answered by e-mail" } | Out-Null

Write-Host "`n25. Ops repairs (incident retry, process instance modification, migration to the newest version)"
function Get-Repair($orderId) { Invoke-RestMethod -Uri "$BaseUrl/orders/$orderId/repair" -Headers $auth }
function Wait-Repair($orderId, [scriptblock]$condition) {
  $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
  do {
    try { $r = Get-Repair $orderId; if (& $condition $r) { return $r } } catch { }
    Start-Sleep -Milliseconds 1000
  } while ((Get-Date) -lt $deadline)
  return $r
}
function Offers($r, $action) { @($r.options | Where-Object { $_.action -eq $action }).Count -gt 0 }
function Post-Repair($orderId, $action) { Post-Support "/orders/$orderId/repair" @{ action = $action } }

$rp1 = New-Order @{ customerEmail = $email; amount = 40; simulateShippingOutage = $true; items = $item }
$rp2 = New-Order @{ customerEmail = $email; amount = 40; simulateShippingOutage = $true; items = $item }
$rp3 = New-Order @{ customerEmail = $email; amount = 5000; items = $item }

$r = Wait-Repair $rp1 { param($r) Offers $r "RETRY_SHIPPING" }
Check "a failed shipment offers retry and shipping by hand" ((Offers $r "RETRY_SHIPPING") -and (Offers $r "SHIP_MANUALLY") -and $r.incident -like "*unavailable*")
Check "a new order runs on the newest version: no move offered" ($r.version -eq $r.latestVersion -and -not (Offers $r "MOVE_TO_LATEST"))
$x = Post-Repair $rp1 "RERUN_AI_REVIEW"
Check "a repair that doesn't fit where the order is: 409 with the reason" ($x.code -eq 409 -and $x.detail -like "*not waiting for approval*")
$x = Post-Repair $rp1 "RETRY_SHIPPING"
$o = Wait-Order $rp1 { param($o) $o.order.trackingNumber -and (Has-Step $o "ReceiveTask_AwaitDelivery") -and -not $o.process.hasIncident }
Check "retry: incident resolved, the worker ships, the order waits for delivery" ($x.code -eq 200 -and $x.body.operator -eq "api" -and $o.order.trackingNumber -like "TRK-*" -and (Has-Step $o "ReceiveTask_AwaitDelivery"))
Check "retrying again when there is no incident: 409" ((Post-Repair $rp1 "RETRY_SHIPPING").code -eq 409)

$r = Wait-Repair $rp2 { param($r) Offers $r "SHIP_MANUALLY" -and (Offers $r "RETRY_SHIPPING") }
$x = Post-Repair $rp2 "SHIP_MANUALLY"
$o = Wait-Order $rp2 { param($o) (Has-Step $o "ReceiveTask_AwaitDelivery") -and -not $o.process.hasIncident }
Check "ship by hand: modification ends 'Ship order' and starts waiting for delivery" ($x.code -eq 200 -and (Has-Step $o "ReceiveTask_AwaitDelivery") -and -not (Has-Step $o "Task_ShipOrder") -and -not $o.process.hasIncident)
Check "the manual tracking number is on the order" ($o.order.trackingNumber -like "MANUAL-*" -and $o.order.status -eq "SHIPPED")
Post-Action $rp2 "delivery-confirmed"
$o = Wait-Order $rp2 { param($o) $o.order.status -eq "COMPLETED" }
Check "after the skip the rest of the process runs as usual" ($o.order.status -eq "COMPLETED")

$r = Wait-Repair $rp3 { param($r) Offers $r "RERUN_AI_REVIEW" }
$x = Post-Repair $rp3 "RERUN_AI_REVIEW"
$r = Wait-Repair $rp3 { param($r) (Offers $r "RERUN_AI_REVIEW") -and @($r.history).Count -ge 1 }
Check "re-run AI review: modification closes the approval, the review opens it again" ($x.code -eq 200 -and (Offers $r "RERUN_AI_REVIEW") -and $r.history[0].action -eq "RERUN_AI_REVIEW")
$x = Post-Repair $rp3 "MOVE_TO_LATEST"
Check "moving an order already on the newest version: 409" ($x.code -eq 409 -and $x.detail -like "*newest version*")
Check "unknown repair: 400" ((Post-Repair $rp3 "DELETE_EVERYTHING").code -eq 400)
Check "repair on an unknown order: 404" ((Post-Repair "ORD-NOPE" "RETRY_SHIPPING").code -eq 404)
Approve-Order $rp3 "Checked after the re-run" | Out-Null

# PowerShell 5.1 hands a JSON array over as one object: unroll it
$procs = @(Invoke-RestMethod -Uri "$BaseUrl/ops/processes" -Headers $auth | ForEach-Object { $_ })
$op = $procs | Where-Object { $_.processId -eq "order-process" } | Select-Object -First 1
Check "process versions: every app process, newest version listed" ($procs.Count -eq 14 -and $op.latestVersion -ge 1 -and @($op.versions | Where-Object { $_.version -eq $op.latestVersion }).Count -eq 1)
$x = Post-Support "/ops/migrations" @{ processId = "order-process"; fromVersion = $op.latestVersion }
Check "migrating from the newest version: 409" ($x.code -eq 409)
Check "a migration batch is capped: 400" ((Post-Support "/ops/migrations" @{ processId = "order-process"; fromVersion = 1; limit = 500 }).code -eq 400)
Check "unknown process: 409" ((Post-Support "/ops/migrations" @{ processId = "nope"; fromVersion = 1 }).code -eq 409)
# One leftover instance of an older version, if there is one: it moves, or Camunda says why not (never a 5xx)
$old = @($op.versions | Where-Object { $_.version -lt $op.latestVersion -and $_.running -gt 0 }) | Select-Object -Last 1
if ($old) {
  $x = Post-Support "/ops/migrations" @{ processId = "order-process"; fromVersion = $old.version; limit = 1 }
  $reasons = @($x.body.refused | Where-Object { $_.reason })
  Check "one v$($old.version) instance: moved, or refused with Camunda's reason" ($x.code -eq 200 -and ($x.body.moved + @($x.body.refused).Count) -eq 1 -and $reasons.Count -eq @($x.body.refused).Count -and $x.body.toVersion -eq $op.latestVersion)
} else {
  Check "no instance on an older version to move (nothing to check)" $true
}
$log = (Invoke-RestMethod -Uri "$BaseUrl/ops/log?limit=50" -Headers $auth).entries
Check "the operator log has the repairs, with who did them" (@($log | Where-Object { $_.orderId -eq $rp1 -and $_.action -eq "RETRY_SHIPPING" -and $_.operator -eq "api" }).Count -eq 1)

Write-Host "`n26. Process heatmap (process definition statistics, element instance search)"
function Get-Heat($processId, $window = "RUNNING") { Invoke-RestMethod -Uri "$BaseUrl/ops/heatmap/$processId`?window=$window" -Headers $auth }
function Heat-Step($h, $elementId) { $h.steps | Where-Object { $_.elementId -eq $elementId } | Select-Object -First 1 }
function Get-Waiting($processId, $elementId) {
  @((Invoke-RestMethod -Uri "$BaseUrl/ops/heatmap/$processId/steps/$elementId`?limit=50" -Headers $auth).instances | ForEach-Object { $_ })
}

$hm1 = New-Order @{ customerEmail = $email; amount = 5000; items = $item }
$o = Wait-Order $hm1 { param($o) Has-Step $o "UserTask_ApproveOrder" }
# The statistics come from the search data, which lags a moment behind the engine
$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
do {
  $waiting = Get-Waiting "order-process" "UserTask_ApproveOrder"
  # The list holds the 50 longest-waiting: with more than that waiting, the new order can't be in it
  $found = @($waiting | Where-Object { $_.orderId -eq $hm1 }).Count -eq 1 -or $waiting.Count -ge 50
  if (-not $found) { Start-Sleep -Seconds 1 }
} until ($found -or (Get-Date) -gt $deadline)
$h = Get-Heat "order-process"
$s = Heat-Step $h "UserTask_ApproveOrder"
Check "a new order waiting for approval is counted at 'Approve order'" ($s.here -ge 1 -and $s.name -eq "Approve order" -and $s.oldestSince -and $s.onLatest)
Check "who waits there: the new order is in the list, the longest-waiting first" ($found -and [DateTime]$waiting[0].since -le [DateTime]$waiting[-1].since)
Check "running instances counted once each, incidents among them" ($h.instances -ge 1 -and $h.withIncident -le $h.instances -and $h.latestVersion -ge 1)
$d = Get-Heat "order-process" "DAY"
Check "last 24 hours: orders that went through 'Register order'" ((Heat-Step $d "Task_RegisterOrder").completed -ge 1 -and $d.instances -ge 1)

# Earlier in this run, the outage order ran out of retries at "Ship order" in the shipping child
$sh = Get-Heat "shipping-process"
$ship = Heat-Step $sh "Task_ShipOrder"
Check "shipping-process: 'Ship order' shows its incidents" ($ship.incidents -ge 1 -and $ship.here -ge $ship.incidents -and $sh.withIncident -ge 1)
$w = Get-Waiting "shipping-process" "Task_ShipOrder"
Check "waiting shipping instances lead to their order (the parent instance)" (@($w | Where-Object { $_.orderId -and $_.hasIncident }).Count -ge 1)

$xml = (Invoke-WebRequest -Uri "$BaseUrl/ops/heatmap/order-process/diagram" -Headers $auth -UseBasicParsing).Content
Check "the diagram is the newest version's BPMN with its layout" ($xml -like "*BPMNShape*" -and $xml -like "*UserTask_ApproveOrder*")
Check "heatmap of an unknown process: 409" ((Get-StatusCode "GET" "$BaseUrl/ops/heatmap/nope") -eq 409)
Check "unknown window: 400" ((Get-StatusCode "GET" "$BaseUrl/ops/heatmap/order-process?window=WEEK") -eq 400)
Check "the waiting list is capped: 400" ((Get-StatusCode "GET" "$BaseUrl/ops/heatmap/order-process/steps/UserTask_ApproveOrder?limit=500") -eq 400)
Approve-Order $hm1 "Checked in the heatmap test" | Out-Null

Write-Host "`n27. Shipping carrier (business rule task calling a decision requirements graph)"
function Get-Quote($body) { Post-Support "/shipping/quote" $body }
function Get-ShipWhy($orderId) { Invoke-RestMethod -Uri "$BaseUrl/orders/$orderId/shipping-decision" -Headers $auth }
function Rule-Of($why, $decisionId) { ($why.decisions | Where-Object { $_.decisionId -eq $decisionId } | Select-Object -First 1).ruleId }

$q = Get-Quote @{ shippingCountry = "nl"; items = @(@{ sku = "SKU-1"; quantity = 4 }, @{ sku = "SKU-2"; quantity = 3 }) }
Check "quote: 7 units to NL is a large EU parcel, DHL Europaket for 19.90" ($q.code -eq 200 -and $q.body.choice.carrier -eq "DHL" -and $q.body.choice.service -eq "Europaket" -and [double]$q.body.choice.cost -eq 19.9)
Check "quote: the two required decisions ran first, each with its matched rule" (@($q.body.decisions).Count -eq 3 -and $q.body.decisions[0].decisionId -eq "parcelSize" -and (Rule-Of $q.body "parcelSize") -eq "Rule_Large" -and (Rule-Of $q.body "shippingZone") -eq "Rule_ZoneEu")
$q = Get-Quote @{ items = $item }
Check "quote without a country: Germany, a small parcel with DPD for 4.50" ($q.body.choice.carrier -eq "DPD" -and [double]$q.body.choice.cost -eq 4.5)
Check "quote: country must be two letters, items are required: 400" ((Get-Quote @{ shippingCountry = "Holland"; items = $item }).code -eq 400 -and (Get-Quote @{ shippingCountry = "NL"; items = @() }).code -eq 400)

$sc1 = New-Order @{ customerEmail = $email; amount = 40; items = $item; shippingCountry = "at"; expressShipping = $true }
$o = Wait-Order $sc1 { param($o) $o.order.shipping.carrier }
Check "an express order to Austria ships with UPS Express Saver" ($o.order.shipping.carrier -eq "UPS" -and $o.order.shipping.service -eq "Express Saver" -and [double]$o.order.shipping.cost -eq 29.9 -and $o.order.shipping.country -eq "AT" -and $o.order.shipping.express)
$why = $null
$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
do { $why = Get-ShipWhy $sc1; if (-not $why.decided) { Start-Sleep -Seconds 1 } } until ($why.decided -or (Get-Date) -gt $deadline)
Check "why: 'Choose carrier' evaluated three decisions; the top one matched the EU express rule" ($why.decided -and @($why.decisions).Count -eq 3 -and (Rule-Of $why "shipping-carrier") -eq "Rule_EuExpress" -and $why.choice.carrier -eq "UPS")
$o = Get-Order $happy
Check "an order without country or express: Germany, standard (DPD or, for a large parcel, DHL)" ($o.order.shipping.country -eq "DE" -and -not $o.order.shipping.express -and $o.order.shipping.carrier -in @("DPD", "DHL") -and $o.order.shipping.service -ne "Express")
Check "an order that never shipped has nothing to explain" (-not (Get-ShipWhy $approval).decided)
Check "an order with a country that isn't two letters: 400" ((Get-StatusCode "POST" "$BaseUrl/orders" (@{ customerEmail = $email; amount = 40; items = $item; shippingCountry = "Austria" } | ConvertTo-Json -Depth 5)) -eq 400)
Check "shipping decision of an unknown order: 404" ((Get-StatusCode "GET" "$BaseUrl/orders/ORD-NOPE/shipping-decision") -eq 404)

Write-Host "`n28. Photos on returns (Camunda document store, document preview in the inspection form)"
Add-Type -AssemblyName System.Net.Http
function Send-Photo($returnId, [byte[]]$bytes, $fileName, $contentType) {
  $client = New-Object System.Net.Http.HttpClient
  try {
    $client.DefaultRequestHeaders.Authorization = New-Object System.Net.Http.Headers.AuthenticationHeaderValue("Basic", $token)
    $form = New-Object System.Net.Http.MultipartFormDataContent
    $file = New-Object System.Net.Http.ByteArrayContent(, $bytes)
    $file.Headers.ContentType = [System.Net.Http.Headers.MediaTypeHeaderValue]::Parse($contentType)
    $form.Add($file, "file", $fileName)
    $res = $client.PostAsync("$BaseUrl/returns/$returnId/photos", $form).Result
    $text = $res.Content.ReadAsStringAsync().Result
    $body = $null; try { $body = $text | ConvertFrom-Json } catch { }
    return @{ code = [int]$res.StatusCode; body = $body; location = "$($res.Headers.Location)" }
  } finally { $client.Dispose() }
}
function Get-PhotoBytes($url) {
  $client = New-Object System.Net.Http.HttpClient
  try {
    $client.DefaultRequestHeaders.Authorization = New-Object System.Net.Http.Headers.AuthenticationHeaderValue("Basic", $token)
    $res = $client.GetAsync("$BaseUrl$url").Result
    return @{ code = [int]$res.StatusCode; type = "$($res.Content.Headers.ContentType)"; nosniff = (@($res.Headers.GetValues("X-Content-Type-Options")) -contains "nosniff"); bytes = $res.Content.ReadAsByteArrayAsync().Result }
  } finally { $client.Dispose() }
}
$png = [Convert]::FromBase64String("iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAIAAAD91JpzAAAAEklEQVR4nGM4oaFxQkODAUIBACEuBGGeECA5AAAAAElFTkSuQmCC")

$ph = New-Order @{ customerEmail = $email; amount = 40; items = $item }
Wait-Order $ph { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
Post-Action $ph "delivery-confirmed"
Wait-Order $ph { param($o) $o.order.status -eq "COMPLETED" } | Out-Null
$phRet = Request-Return $ph "DAMAGED"
$r = Wait-Return $phRet { param($r) $r.return.processInstanceKey }

$up = Send-Photo $phRet $png "C:\fakepath\Dent on the box.PNG" "image/png"
Check "a photo is stored (201), named safely, with its document id from Camunda" ($up.code -eq 201 -and $up.body.fileName -eq "Dent-on-the-box.png" -and $up.body.documentId -and $up.location -eq $up.body.url)
$got = Get-PhotoBytes $up.body.url
Check "the photo comes back byte for byte as image/png, with nosniff" ($got.code -eq 200 -and $got.type -eq "image/png" -and $got.nosniff -and [Convert]::ToBase64String($got.bytes) -eq [Convert]::ToBase64String($png))
$svg = [Text.Encoding]::UTF8.GetBytes('<svg xmlns="http://www.w3.org/2000/svg" onload="alert(1)"/>')
Check "a file that isn't a picture is refused (400), whatever its name and type say" ((Send-Photo $phRet $svg "dent.png" "image/png").code -eq 400)
$big = New-Object byte[] (5MB + 10); $big[0] = 0xFF; $big[1] = 0xD8; $big[2] = 0xFF
Check "a photo over 5 MB is refused (413)" ((Send-Photo $phRet $big "huge.jpg" "image/jpeg").code -eq 413)
$second = Send-Photo $phRet $png "second.png" "image/png"
$r = Get-Return $phRet
Check "the return lists its photos" ($second.code -eq 201 -and @($r.photos).Count -eq 2 -and $r.photos[0].photoId -eq $up.body.photoId)
Check "removing a photo (204) deletes it" ((Get-StatusCode "DELETE" "$BaseUrl$($second.body.url)") -eq 204 -and @((Get-Return $phRet).photos).Count -eq 1 -and (Get-StatusCode "GET" "$BaseUrl$($second.body.url)") -eq 404)
for ($i = 0; $i -lt 4; $i++) { Send-Photo $phRet $png "more-$i.png" "image/png" | Out-Null }
Check "at most 5 photos per return (409 for the sixth)" ((Send-Photo $phRet $png "sixth.png" "image/png").code -eq 409 -and @((Get-Return $phRet).photos).Count -eq 5)
Check "photos of an unknown return: 404" ((Send-Photo "RET-NOPE" $png "x.png" "image/png").code -eq 404 -and (Get-StatusCode "GET" "$BaseUrl/returns/RET-NOPE/photos") -eq 404)
Receive-AndInspect $phRet $true "DAMAGED" "Photos confirm transport damage"
$r = Wait-Return $phRet { param($r) $r.return.status -eq "REFUNDED" }
Check "after the inspection the photos stay, but none can be added or removed (409)" ($r.return.status -eq "REFUNDED" -and @($r.photos).Count -eq 5 -and (Send-Photo $phRet $png "late.png" "image/png").code -eq 409 -and (Get-StatusCode "DELETE" "$BaseUrl$($up.body.url)") -eq 409 -and (Get-PhotoBytes $up.body.url).code -eq 200)

Write-Host "`n29. Bulk actions (Camunda batch operations on selected orders only)"
function Get-Bulk($key) { Invoke-RestMethod -Uri "$BaseUrl/ops/bulk/$key" -Headers $auth }
function Wait-Bulk($key) {
  $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
  do {
    try { $b = Get-Bulk $key; if ($b.state -in @("COMPLETED", "PARTIALLY_COMPLETED", "FAILED", "CANCELED")) { return $b } } catch { }
    Start-Sleep -Milliseconds 1000
  } while ((Get-Date) -lt $deadline)
  return $b
}
function Get-Candidates($kind) { @(Invoke-RestMethod -Uri "$BaseUrl/ops/bulk/candidates?kind=$kind&limit=50" -Headers $auth | ForEach-Object { $_ }) }

$bk1 = New-Order @{ customerEmail = $email; amount = 40; items = $item; simulateShippingOutage = $true }
$bk2 = New-Order @{ customerEmail = $email; amount = 40; items = $item; simulateShippingOutage = $true }
$bk3 = New-Order @{ customerEmail = $email; amount = 40; items = $item }
$deadline = (Get-Date).AddSeconds(90)
do {
  $cands = Get-Candidates "INCIDENT"
  $mine = @($cands | Where-Object { $_.orderId -in @($bk1, $bk2) })
  if ($mine.Count -lt 2) { Start-Sleep -Seconds 2 }
} until ($mine.Count -eq 2 -or (Get-Date) -gt $deadline)
Check "orders with a shipping outage are listed as candidates, the incident in shipping-process" ($mine.Count -eq 2 -and @($mine | Where-Object { $_.incident -and $_.incidentIn -eq "shipping-process" }).Count -eq 2)
Wait-Order $bk3 { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null

$x = Post-Support "/ops/bulk" @{ action = "RETRY_INCIDENTS"; orderIds = @($bk1, $bk2, $bk3, "ORD-NOPE") }
$batch = @($x.body.batches)
$reasons = @($x.body.skipped | ForEach-Object { "$($_.orderId): $($_.reason)" })
Check "retry: one batch for exactly the two shipping instances with an incident" ($x.code -eq 200 -and $batch.Count -eq 1 -and $batch[0].total -eq 2 -and @($batch[0].items | Where-Object { $_.processId -eq "shipping-process" -and $_.orderId -in @($bk1, $bk2) }).Count -eq 2)
Check "retry: an order without incident and an unknown order are skipped, with the reason" ($reasons -contains "${bk3}: No open incident." -and $reasons -contains "ORD-NOPE: Unknown order.")
$done = Wait-Bulk $batch[0].batchOperationKey
Check "the batch operation completes, instance by instance" ($done.state -eq "COMPLETED" -and $done.completed -eq 2 -and $done.failed -eq 0)
$o1 = Wait-Order $bk1 { param($o) $o.order.trackingNumber }
$o2 = Wait-Order $bk2 { param($o) $o.order.trackingNumber }
Check "both orders ship after the retry" ($o1.order.trackingNumber -like "TRK-*" -and $o2.order.trackingNumber -like "TRK-*")
$recent = @(Invoke-RestMethod -Uri "$BaseUrl/ops/bulk?limit=5" -Headers $auth | ForEach-Object { $_ })
Check "the bulk action is in the list, and in each order's operator log" (@($recent | Where-Object { $_.batchOperationKey -eq $batch[0].batchOperationKey }).Count -eq 1 -and @((Get-Repair $bk1).history | Where-Object { $_.action -eq "BULK_RETRY_INCIDENTS" }).Count -eq 1)

$x = Post-Support "/ops/bulk" @{ action = "MOVE_TO_LATEST"; orderIds = @($bk3) }
Check "move: an order on the newest version has nothing to do (200, skipped)" ($x.code -eq 200 -and @($x.body.batches).Count -eq 0 -and $x.body.skipped[0].reason -eq "Already on the newest version.")
# Only orders this script placed (in earlier runs) are moved
$old = $null
foreach ($c in (Get-Candidates "OUTDATED")) {
  if ((Get-Order $c.orderId).order.customerEmail -eq $email) { $old = $c; break }
}
if ($old) {
  $x = Post-Support "/ops/bulk" @{ action = "MOVE_TO_LATEST"; orderIds = @($old.orderId) }
  $all = @($x.body.batches | ForEach-Object { Wait-Bulk $_.batchOperationKey })
  $items = @($all | ForEach-Object { $_.items })
  Check "move: an older order ($($old.orderId), v$($old.version)) migrates in one batch per version; each instance moved or failed with Camunda's reason" ($x.code -eq 200 -and $all.Count -ge 1 -and @($all | Where-Object { $_.state -notin @("COMPLETED", "PARTIALLY_COMPLETED", "FAILED") }).Count -eq 0 -and @($items | Where-Object { $_.state -eq "COMPLETED" -or ($_.state -eq "FAILED" -and $_.error) }).Count -eq $items.Count) "code=$($x.code) batches=$($all.Count) states=$(($all | ForEach-Object { $_.state }) -join ',') items=$(($items | ForEach-Object { $_.state }) -join ',')"
} else {
  Write-Host "  info  no order of this script on an older version to move"
}
Check "bulk: unknown action, no orders or more than 50: 400" ((Post-Support "/ops/bulk" @{ action = "CANCEL"; orderIds = @($bk3) }).code -eq 400 -and (Post-Support "/ops/bulk" @{ action = "RETRY_INCIDENTS"; orderIds = @() }).code -eq 400 -and (Post-Support "/ops/bulk" @{ action = "RETRY_INCIDENTS"; orderIds = @(1..51 | ForEach-Object { "ORD-$_" }) }).code -eq 400)
Check "a batch this app didn't start: 404" ((Get-StatusCode "GET" "$BaseUrl/ops/bulk/1") -eq 404)

Write-Host "`n30. Task inbox (user tasks of all processes: claim, assign, priority, due date)"
function Find-Task($subjectId) {
  $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
  do {
    try {
      $t = @((Invoke-RestMethod -Uri "$BaseUrl/tasks?limit=200" -Headers $auth).tasks | ForEach-Object { $_ } | Where-Object { $_.subject -and $_.subject.id -eq $subjectId })
      if ($t.Count -gt 0) { return $t[0] }
    } catch { }
    Start-Sleep -Milliseconds 1000
  } while ((Get-Date) -lt $deadline)
  return $null
}
function Send-Task($method, $path, $body) {
  $p = @{ Method = $method; Uri = "$BaseUrl$path"; Headers = $auth }
  if ($body) { $p.Body = ($body | ConvertTo-Json); $p.ContentType = "application/json" }
  Invoke-RestMethod @p
}
$tkMe = "E2E Tester $(Get-Random -Maximum 9999)"
$tk1 = New-Order @{ customerEmail = "inbox-$(Get-Random -Maximum 99999999)@example.com"; amount = 5000; items = $item }
$task = Find-Task $tk1
Check "inbox: the order's approval task is listed, with its order, group and priority" ($task -and $task.name -eq "Approve order" -and $task.subject.type -eq "ORDER" -and ($task.candidateGroups -contains "approvers") -and $task.priority -eq 50 -and -not $task.assignee)
if ($task) {
  $k = $task.userTaskKey
  $unassigned = @((Invoke-RestMethod -Uri "$BaseUrl/tasks?view=UNASSIGNED&group=approvers&limit=200" -Headers $auth).tasks | ForEach-Object { $_ } | Where-Object { $_.userTaskKey -eq $k })
  Check "inbox: it's in the unassigned view of group approvers" ($unassigned.Count -eq 1)
  $c = Send-Task POST "/tasks/$k/assignment" @{ assignee = $tkMe }
  Check "claim: assigned to me" ($c.assignee -eq $tkMe)
  Check "someone else can't take a claimed task without override (409), even before the search data catches up" ((Get-StatusCode POST "$BaseUrl/tasks/$k/assignment" '{"assignee": "Ben"}') -eq 409)
  $mine = @((Invoke-RestMethod -Uri "$BaseUrl/tasks?view=MINE&me=$([uri]::EscapeDataString($tkMe))" -Headers $auth).tasks | ForEach-Object { $_ } | Where-Object { $_.userTaskKey -eq $k })
  Check "the task is in my view" ($mine.Count -eq 1)
  $b = Send-Task POST "/tasks/$k/assignment" @{ assignee = "Ben"; override = $true }
  Check "take over with override: assigned to Ben" ($b.assignee -eq "Ben")
  $due = (Get-Date).ToUniversalTime().AddDays(2).ToString("yyyy-MM-ddTHH:mm:ssZ")
  $u = Send-Task PATCH "/tasks/$k" @{ priority = 75; dueDate = $due }
  Check "priority 75 and a new due date" ($u.priority -eq 75 -and $u.dueDate -and -not $u.overdue)
  # Camunda has the changes (not only the app): wait until its search data shows them
  $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
  do {
    $raw = Invoke-RestMethod -Method Post -Uri "$CamundaUrl/v2/user-tasks/search" -ContentType "application/json" -Body (@{ filter = @{ userTaskKey = "$k" } } | ConvertTo-Json)
    $r = @($raw.items | ForEach-Object { $_ })[0]
    if ($r -and $r.assignee -eq "Ben" -and $r.priority -eq 75 -and $r.dueDate) { break }
    Start-Sleep -Milliseconds 1000
  } while ((Get-Date) -lt $deadline)
  Check "Camunda's own task has assignee Ben, priority 75 and the due date (as Tasklist shows it)" ($r -and $r.assignee -eq "Ben" -and $r.priority -eq 75 -and $r.dueDate)
  $n = Send-Task DELETE "/tasks/$k/assignment" $null
  Check "unassign" (-not $n.assignee)
  Check "validation: bad view, priority 101, no change, empty assignee: 400" ((Get-StatusCode GET "$BaseUrl/tasks?view=EVERYTHING") -eq 400 -and (Get-StatusCode PATCH "$BaseUrl/tasks/$k" '{"priority": 101}') -eq 400 -and (Get-StatusCode PATCH "$BaseUrl/tasks/$k" '{}') -eq 400 -and (Get-StatusCode POST "$BaseUrl/tasks/$k/assignment" '{"assignee": ""}') -eq 400)
  Check "unknown task: 404" ((Get-StatusCode GET "$BaseUrl/tasks/1") -eq 404)
  Post-Action $tk1 "cancel"
  $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
  do { $gone = Get-StatusCode POST "$BaseUrl/tasks/$k/assignment" '{"assignee": "Ben"}'; if ($gone -eq 409) { break }; Start-Sleep -Milliseconds 1000 } while ((Get-Date) -lt $deadline)
  Check "a cancelled order's task is no longer open: 409" ($gone -eq 409)
}

Write-Host "`n31. Timeline (element instance history with durations)"
# Polls a timeline until the condition holds (the search data fills in over a few seconds)
function Wait-Timeline($path, [scriptblock]$condition) {
  $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
  do {
    try { $t = Invoke-RestMethod -Uri "$BaseUrl$path" -Headers $auth; if (& $condition $t) { return $t } } catch { }
    Start-Sleep -Milliseconds 1000
  } while ((Get-Date) -lt $deadline)
  return $t
}
function Steps($t, $name) { @($t.entries | ForEach-Object { $_ } | Where-Object { $_.name -eq $name }) }
$tl = Wait-Timeline "/orders/$happy/timeline" { param($t) $t.available -and $t.instances[0].endedAt -and (Steps $t "Wait for delivery confirmation").Count -gt 0 }
$entries = @($tl.entries | ForEach-Object { $_ })
$starts = @($entries | ForEach-Object { [datetime]$_.startedAt })
$sorted = $true; for ($i = 1; $i -lt $starts.Count; $i++) { if ($starts[$i] -lt $starts[$i - 1]) { $sorted = $false } }
Check "timeline of a completed order: order-process and the shipping-process it called, both ended, with durations" ($tl.available -and $tl.instances[0].processId -eq "order-process" -and $tl.instances[0].state -eq "COMPLETED" -and $tl.instances[0].durationMs -gt 0 -and @($tl.instances | ForEach-Object { $_ } | Where-Object { $_.processId -eq "shipping-process" -and $_.endedAt }).Count -eq 1)
Check "its steps: in start order, the shipping steps one level in, no flows or gateways" ($sorted -and (Steps $tl "Register order")[0].state -eq "COMPLETED" -and (Steps $tl "Register order")[0].durationMs -ge 0 -and (Steps $tl "Ship order")[0].depth -eq 1 -and (Steps $tl "Wait for delivery confirmation")[0].state -eq "COMPLETED" -and @($entries | Where-Object { $_.type -in @("SEQUENCE_FLOW", "EXCLUSIVE_GATEWAY", "PARALLEL_GATEWAY", "PROCESS") }).Count -eq 0)
Check "the slowest steps: at most 3, longest first, no call activity or sub-process" (@($tl.slowest).Count -ge 1 -and @($tl.slowest).Count -le 3 -and @($tl.slowest | Where-Object { $_.type -in @("CALL_ACTIVITY", "SUB_PROCESS") }).Count -eq 0 -and $tl.slowest[0].durationMs -ge $tl.slowest[-1].durationMs)
$tl = Wait-Timeline "/orders/$outage/timeline" { param($t) @(Steps $t "Ship order" | Where-Object { $_.incident }).Count -gt 0 }
$ship = @(Steps $tl "Ship order")[0]
Check "an order stuck at shipping: 'Ship order' still running, with its open incident" ($ship -and $ship.state -eq "ACTIVE" -and $ship.incident.state -eq "ACTIVE" -and $ship.incident.message -and $ship.durationMs -gt 0)
$tl = Wait-Timeline "/orders/$bk1/timeline" { param($t) @(Steps $t "Ship order" | Where-Object { $_.incident -and $_.incident.state -eq "RESOLVED" -and $_.state -eq "COMPLETED" }).Count -gt 0 }
Check "an order the bulk retry repaired: 'Ship order' done, its incident resolved" (@(Steps $tl "Ship order" | Where-Object { $_.incident -and $_.incident.state -eq "RESOLVED" -and $_.state -eq "COMPLETED" }).Count -gt 0)
$tl = Wait-Timeline "/returns/$phRet/timeline" { param($t) $t.available }
$tc = Wait-Timeline "/support-cases/$case/timeline" { param($t) $t.available }
Check "returns and support cases have a timeline too" ($tl.instances[0].processId -eq "return-process" -and $tc.instances[0].processId -eq "support-case" -and @($tc.entries).Count -gt 0)
Check "timeline of an unknown order: 404" ((Get-StatusCode GET "$BaseUrl/orders/NOPE-123/timeline") -eq 404)

Write-Host "`n32. Job workers (Camunda job search per job type)"
$jm = Invoke-RestMethod -Uri "$BaseUrl/ops/jobs" -Headers $auth
$jt = @{}; $jm.types | ForEach-Object { $jt[$_.type] = $_ }
Check "job types from the BPMN: a service task, a task listener, an execution listener and a connector, each with its process" ($jt["ship-order"] -and ($jt["ship-order"].processes -contains "shipping-process") -and $jt["approval-four-eyes"].kind -eq "TASK_LISTENER" -and $jt["approval-opened"].kind -eq "EXECUTION_LISTENER" -and $jt["io.camunda:http-json:1"].connector)
Check "register-order: jobs done, and the worker that did the last one" ($jt["register-order"].completed -ge 1 -and $jt["register-order"].lastWorker -like "*register*" -and $jt["register-order"].lastCompletedAt)
$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
do {
  $jm = Invoke-RestMethod -Uri "$BaseUrl/ops/jobs" -Headers $auth
  $fail = @($jm.outOfRetries | ForEach-Object { $_ } | Where-Object { $_.orderId -eq $outage })
  if ($fail.Count -gt 0) { break }
  Start-Sleep -Milliseconds 2000
} while ((Get-Date) -lt $deadline)
$ship = @($jm.types | ForEach-Object { $_ } | Where-Object { $_.type -eq "ship-order" })[0]
Check "ship-order out of retries: health INCIDENTS, and the outage order is listed with its error (through the shipping instance's parent)" ($ship.outOfRetries -ge 1 -and $ship.health -eq "INCIDENTS" -and $fail.Count -eq 1 -and $fail[0].errorMessage -like "*unavailable*" -and $jm.incidents -ge $ship.outOfRetries)
$card = @($jm.types | ForEach-Object { $_ } | Where-Object { $_.type -eq "charge-card" })[0]
Check "charge-card: declined cards are BPMN errors (CARD_DECLINED), not failures" ($card.errorsThrown -ge 1 -and $card.topErrorCode -eq "CARD_DECLINED" -and $card.outOfRetries -eq 0)
$cd = Invoke-RestMethod -Uri "$BaseUrl/ops/jobs/charge-card?limit=100" -Headers $auth
Check "charge-card's latest jobs: done and BPMN-error jobs with their order, worker and error code" (@($cd.jobs | Where-Object { $_.state -eq "COMPLETED" -and $_.orderId -and $_.worker }).Count -ge 1 -and @($cd.jobs | Where-Object { $_.state -eq "ERROR_THROWN" -and $_.errorCode -eq "CARD_DECLINED" -and $_.orderId }).Count -ge 1)
Check "jobs: limit over 100 or a bad type: 400" ((Get-StatusCode GET "$BaseUrl/ops/jobs/charge-card?limit=101") -eq 400 -and (Get-StatusCode GET "$BaseUrl/ops/jobs/a%20b") -eq 400)

Write-Host "`n33. Shipping rates editor (DMN deployed as a new version, and back)"
function Send-Rates($method, $path, $body) {
  try {
    $r = Invoke-WebRequest -Method $method -Uri "$BaseUrl$path" -Headers $auth -ContentType "application/json" -Body ($body | ConvertTo-Json -Depth 5) -UseBasicParsing
    return @{ code = [int]$r.StatusCode; body = ($r.Content | ConvertFrom-Json) }
  } catch {
    if ($_.Exception.Response) { return @{ code = [int]$_.Exception.Response.StatusCode; body = $null } }
    throw
  }
}
function Get-Quote() {
  (Invoke-RestMethod -Method Post -Uri "$BaseUrl/shipping/quote" -Headers $auth -ContentType "application/json" -Body '{"shippingCountry": "DE", "expressShipping": false, "items": [{"sku": "SKU-1", "quantity": 1}]}').choice
}
$rt0 = Invoke-RestMethod -Uri "$BaseUrl/shipping/rates" -Headers $auth
$small0 = @($rt0.rules | ForEach-Object { $_ } | Where-Object { $_.ruleId -eq "Rule_DomesticSmall" })[0]
Check "rates: the carrier table's rows from the newest version, top to bottom" ($rt0.version -ge 1 -and @($rt0.rules).Count -ge 5 -and $rt0.rules[0].index -eq 1 -and $small0.zone -eq "DOMESTIC" -and $small0.size -eq "SMALL" -and $small0.cost -gt 0)
$newCost = [math]::Round([double]$small0.cost + 0.75, 2)
$restored = $false
try {
  $up = Send-Rates PUT "/shipping/rates" @{ baseVersion = $rt0.version; note = "E2E test"; rules = @(@{ ruleId = "Rule_DomesticSmall"; cost = $newCost }) }
  Check "a new small-parcel cost is deployed as the next version" ($up.code -eq 200 -and $up.body.version -eq ($rt0.version + 1) -and @($up.body.rules | Where-Object { $_.ruleId -eq "Rule_DomesticSmall" })[0].cost -eq $newCost)
  Check "the quote uses the new version at once" ((Get-Quote).cost -eq $newCost)
  $rtOrder = New-Order @{ customerEmail = "rates-$(Get-Random -Maximum 99999999)@example.com"; amount = 40; items = $item; shippingCountry = "DE" }
  $o = Wait-Order $rtOrder { param($o) $o.order.shipping.carrier }
  Check "an order shipped now pays the new cost (the business rule task calls the latest version)" ($o.order.shipping.carrier -eq $small0.carrier -and $o.order.shipping.cost -eq $newCost)
  Check "a change based on an older version: 409 (someone else deployed meanwhile)" ((Send-Rates PUT "/shipping/rates" @{ baseVersion = $rt0.version; rules = @(@{ ruleId = "Rule_DomesticSmall"; cost = 9 }) }).code -eq 409)
  $bad = @(
    (Send-Rates PUT "/shipping/rates" @{ baseVersion = $up.body.version; rules = @(@{ ruleId = "Rule_DomesticSmall"; cost = 1000 }) }).code,
    (Send-Rates PUT "/shipping/rates" @{ baseVersion = $up.body.version; rules = @(@{ ruleId = "Rule_DomesticSmall"; carrier = 'DPD"/><x' }) }).code,
    (Send-Rates PUT "/shipping/rates" @{ baseVersion = $up.body.version; rules = @(@{ ruleId = "Rule_Nope"; cost = 1 }) }).code,
    (Send-Rates PUT "/shipping/rates" @{ baseVersion = $up.body.version; rules = @(@{ ruleId = "Rule_DomesticSmall"; cost = $newCost }) }).code)
  Check "cost over 999.99, a carrier with markup, an unknown rule or no change: 400" (@($bad | Where-Object { $_ -ne 400 }).Count -eq 0) "got $($bad -join ',')"
  $vs = @(Invoke-RestMethod -Uri "$BaseUrl/shipping/rates/versions?limit=5" -Headers $auth | ForEach-Object { $_ })
  Check "versions: the new one is the newest, edited by the operator, with what changed" ($vs[0].version -eq $up.body.version -and $vs[0].current -and $vs[0].source -eq "EDITOR" -and $vs[0].operator -eq $User -and $vs[0].note -eq "E2E test" -and $vs[0].changes[0] -like "Domestic, small: cost*")
  $back = Send-Rates POST "/shipping/rates/versions/$($rt0.version)/restore" @{ baseVersion = $up.body.version; note = "E2E: back to the original rates" }
  $restored = $back.code -eq 200
  Check "deploying the earlier version again brings the original rates back, as the next version" ($restored -and $back.body.version -eq ($up.body.version + 1) -and ((Get-Quote).cost -eq $small0.cost) -and (($back.body.rules | ConvertTo-Json -Depth 3) -eq ($rt0.rules | ConvertTo-Json -Depth 3)))
  $vs = @(Invoke-RestMethod -Uri "$BaseUrl/shipping/rates/versions?limit=5" -Headers $auth | ForEach-Object { $_ })
  Check "versions: the restored one says where it came from" ($vs[0].source -eq "RESTORED" -and $vs[0].restoredFrom -eq $rt0.version)
} finally {
  if (-not $restored) {
    # Never leave changed rates behind: deploy the original version again
    $now = Invoke-RestMethod -Uri "$BaseUrl/shipping/rates" -Headers $auth
    if ($now.version -ne $rt0.version) { Send-Rates POST "/shipping/rates/versions/$($rt0.version)/restore" @{ baseVersion = $now.version; note = "E2E cleanup" } | Out-Null }
  }
}
$dl = Invoke-WebRequest -Uri "$BaseUrl/shipping/rates/dmn" -Headers $auth -UseBasicParsing
Check "the newest DMN downloads as shipping-carrier.dmn" ($dl.StatusCode -eq 200 -and $dl.Headers["Content-Disposition"] -like "*shipping-carrier.dmn*" -and $dl.Content -like "*DecisionTable_ShippingCarrier*")

Write-Host "`n34. Decision insights (evaluations, rule hits, results)"
$dl = @(Invoke-RestMethod -Uri "$BaseUrl/ops/decisions" -Headers $auth | ForEach-Object { $_ })
$dm = @{}; $dl | ForEach-Object { $dm[$_.decisionId] = $_ }
Check "decisions: every DMN decision of the app, with its evaluations" (@("order-approval", "order-promotions", "shipping-carrier", "parcelSize", "shippingZone", "supplier-choice" | Where-Object { -not $dm[$_] }).Count -eq 0 -and $dm["shipping-carrier"].evaluations -ge 1 -and $dm["order-approval"].lastEvaluatedAt)
# A quote to the Netherlands evaluates shippingZone once more, matching the EU rule; wait until Camunda's search has it
$nlAt = (Get-Date).ToUniversalTime()
Invoke-RestMethod -Method Post -Uri "$BaseUrl/shipping/quote" -Headers $auth -ContentType "application/json" -Body '{"shippingCountry": "NL", "expressShipping": false, "items": [{"sku": "SKU-1", "quantity": 1}]}' | Out-Null
$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
do {
  $raw = Invoke-RestMethod -Method Post -Uri "$CamundaUrl/v2/decision-instances/search" -ContentType "application/json" -Body '{"filter": {"decisionDefinitionId": "shippingZone"}, "sort": [{"field": "evaluationDate", "order": "desc"}], "page": {"limit": 1}}'
  $top = @($raw.items | ForEach-Object { $_ })[0]
  if ($top -and $top.result -eq '"EU"' -and ([datetime]$top.evaluationDate).ToUniversalTime() -ge $nlAt.AddSeconds(-5)) { break }
  Start-Sleep -Milliseconds 1000
} while ((Get-Date) -lt $deadline)
$zi = Invoke-RestMethod -Uri "$BaseUrl/ops/decisions/shippingZone?sample=50" -Headers $auth
$eu = @($zi.rules | ForEach-Object { $_ } | Where-Object { $_.ruleId -eq "Rule_ZoneEu" })[0]
$sum = ($zi.rules | ForEach-Object { $_.hits } | Measure-Object -Sum).Sum + ($zi.olderRuleHits.PSObject.Properties | ForEach-Object { $_.Value } | Measure-Object -Sum).Sum + $zi.noMatch + @($zi.failures).Count
Check "shippingZone (FIRST): the EU rule matched the quote, and every sampled evaluation matched exactly one rule or none" ($zi.hitPolicy -eq "FIRST" -and $eu.hits -ge 1 -and $zi.sampled -ge 1 -and $sum -eq $zi.sampled) "hits+noMatch+failed=$sum sampled=$($zi.sampled)"
Check "its results: the zones it gave, most frequent first" (@($zi.results | Where-Object { $_.result -eq '"EU"' }).Count -eq 1 -and $zi.results[0].count -ge $zi.results[-1].count)
$pi = Invoke-RestMethod -Uri "$BaseUrl/ops/decisions/order-promotions?sample=300" -Headers $auth
$big = @($pi.rules | ForEach-Object { $_ } | Where-Object { $_.ruleId -eq "Rule_BigOrder" })[0]
Check "order-promotions (COLLECT): orders from 500 EUR hit the BIG5 rule; small orders match no rule (nothing applied)" ($pi.hitPolicy -like "COLLECT*" -and $big.hits -ge 1 -and $pi.noMatch -ge 1 -and @($pi.inputLabels).Count -eq 3)
Check "decisions: unknown decision 404, sample over 300: 400" ((Get-StatusCode GET "$BaseUrl/ops/decisions/no-such-decision") -eq 404 -and (Get-StatusCode GET "$BaseUrl/ops/decisions/order-approval?sample=301") -eq 400)

Write-Host "`n35. Message subscriptions (who waits for which message) and sending one"
function Wait-Messages($orderId, [scriptblock]$condition) {
  $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
  do {
    try { $m = Invoke-RestMethod -Uri "$BaseUrl/orders/$orderId/messages" -Headers $auth; if (& $condition $m) { return $m } } catch { }
    Start-Sleep -Milliseconds 1000
  } while ((Get-Date) -lt $deadline)
  return $m
}
function Send-Message($name, $key, $variables = $null) {
  $body = @{ messageName = $name; correlationKey = $key }
  if ($variables) { $body.variables = $variables }
  try {
    $r = Invoke-WebRequest -Method Post -Uri "$BaseUrl/ops/messages/correlate" -Headers $auth -ContentType "application/json" -Body ($body | ConvertTo-Json -Depth 5) -UseBasicParsing
    return @{ code = [int]$r.StatusCode; body = ($r.Content | ConvertFrom-Json) }
  } catch {
    if ($_.Exception.Response) { return @{ code = [int]$_.Exception.Response.StatusCode; body = $null } }
    throw
  }
}
$msgOrder = New-Order @{ customerEmail = "messages-$(Get-Random -Maximum 99999999)@example.com"; amount = 40; items = $item }
$o = Wait-Order $msgOrder { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" }
$m = Wait-Messages $msgOrder { param($m) @($m.waiting | Where-Object { $_.messageName -eq "DeliveryConfirmed" }).Count -eq 1 }
$dw = @($m.waiting | Where-Object { $_.messageName -eq "DeliveryConfirmed" })[0]
Check "the shipping instance waits for DeliveryConfirmed, keyed by the order id, at its receive task" ($dw.correlationKey -eq $msgOrder -and $dw.processId -eq "shipping-process" -and $dw.kind -eq "RECEIVE_TASK" -and $dw.elementId -eq "ReceiveTask_AwaitDelivery")
$listen = @($m.waiting | Where-Object { $_.kind -eq "EVENT_SUBPROCESS" -and $_.correlationKey -eq $msgOrder } | ForEach-Object { $_.messageName } | Sort-Object)
Check "the order listens for CancelOrder and AddressChangeRequested the whole time (event sub-processes)" (($listen -join ",") -eq "AddressChangeRequested,CancelOrder") "listens: $($listen -join ',')"
$sent = Send-Message "DeliveryConfirmed" $msgOrder
Check "sending DeliveryConfirmed: Camunda answers with the shipping instance that got it" ($sent.code -eq 200 -and $sent.body.processInstanceKey -eq $dw.processInstanceKey -and $sent.body.orderId -eq $msgOrder)
$o = Wait-Order $msgOrder { param($o) $o.order.status -eq "COMPLETED" }
Check "the order completes: the message moved the shipping process on" ($o.order.status -eq "COMPLETED")
Check "sending it again: 404, nobody waits for it any more (correlating doesn't buffer, unlike publishing)" ((Send-Message "DeliveryConfirmed" $msgOrder).code -eq 404)
Check "messages that start instances, or that no process uses: 400" ((Send-Message "LowStock" "SKU-1").code -eq 400 -and (Send-Message "NoSuchMessage" "x").code -eq 400 -and (Send-Message "CancelOrder" $msgOrder @{ "1bad" = 1 }).code -eq 400)
# The instance's state and its messages reach Camunda's search one after the other: wait for both
$m = Wait-Messages $msgOrder { param($m) @($m.received | Where-Object { $_.messageName -eq "DeliveryConfirmed" }).Count -eq 1 -and @($m.waiting).Count -eq 0 }
Check "the order's messages: DeliveryConfirmed received, nothing waits any more" (@($m.received | Where-Object { $_.messageName -eq "DeliveryConfirmed" -and $_.elementName -eq "Wait for delivery confirmation" }).Count -eq 1 -and @($m.waiting).Count -eq 0)
$log = (Invoke-RestMethod -Uri "$BaseUrl/ops/log?limit=50" -Headers $auth).entries
Check "sending is in the operator log" (@($log | Where-Object { $_.orderId -eq $msgOrder -and $_.action -eq "SEND_MESSAGE" }).Count -eq 1)
$mo = Invoke-RestMethod -Uri "$BaseUrl/ops/messages" -Headers $auth
$mDel = @($mo.messages | Where-Object { $_.messageName -eq "DeliveryConfirmed" })[0]
$mCan = @($mo.messages | Where-Object { $_.messageName -eq "CancelOrder" })[0]
$mLow = @($mo.messages | Where-Object { $_.messageName -eq "LowStock" })[0]
Check "overview: per message its elements, key expression and counts" ($mDel.correlationKey -eq "=orderId" -and $mDel.received -ge 1 -and $mCan.listensWhileRunning -and $mCan.waiting -ge 1 -and $mLow.startsInstances -and @($mo.recent).Count -ge 1)

Write-Host "`n36. Process variables by scope, and changing one"
function Set-Variable36($orderId, $scopeKey, $name, $value) {
  $body = @{ scopeKey = $scopeKey; name = $name; value = $value } | ConvertTo-Json
  Get-StatusCode PUT "$BaseUrl/orders/$orderId/variables" $body
}
$varOrder = New-Order @{ customerEmail = "variables-$(Get-Random -Maximum 99999999)@example.com"; amount = 40; items = $item }
$o = Wait-Order $varOrder { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" }
$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
do {
  $vv = Invoke-RestMethod -Uri "$BaseUrl/orders/$varOrder/variables" -Headers $auth
  if (@($vv.scopes | Where-Object { $_.processId -eq "shipping-process" }).Count -ge 1 -and @($vv.scopes | Where-Object { $_.elementId -eq "Task_ReserveStock" }).Count -ge 1) { break }
  Start-Sleep -Milliseconds 1000
} while ((Get-Date) -lt $deadline)
$rootScope = @($vv.scopes | Where-Object { $_.type -eq "PROCESS" -and $_.processId -eq "order-process" })[0]
$shipScope = @($vv.scopes | Where-Object { $_.type -eq "PROCESS" -and $_.processId -eq "shipping-process" })[0]
$itemScope = @($vv.scopes | Where-Object { $_.elementId -eq "Task_ReserveStock" -and @($_.variables | Where-Object { $_.name -eq "item" }).Count -eq 1 })[0]
$oid = @($rootScope.variables | Where-Object { $_.name -eq "orderId" })[0]
$tier = @($rootScope.variables | Where-Object { $_.name -eq "customerTier" })[0]
Check "variables by scope: the order, its shipping instance, and the ended per-item reservation with its own item" ($rootScope.active -and $shipScope.active -and $itemScope -and -not $itemScope.active -and $oid.value -eq "`"$varOrder`"" -and $tier.value -eq '"STANDARD"') "scopes: $(@($vv.scopes | ForEach-Object { $_.name }) -join ', ')"
Check "orderId is read-only (the app and =orderId rely on it); variables of a running scope can be changed" (-not $oid.editable -and $oid.readOnlyReason -and $tier.editable)
Check "changing customerTier to VIP in the order's scope: 200" ((Set-Variable36 $varOrder $rootScope.scopeKey "customerTier" '"VIP"') -eq 200)
$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
do {
  $cv = @((Invoke-RestMethod -Method Post -Uri "$CamundaUrl/v2/variables/search" -ContentType "application/json" -Body (@{ filter = @{ name = "customerTier"; processInstanceKey = "$($o.order.processInstanceKey)" } } | ConvertTo-Json -Depth 4)).items | ForEach-Object { $_ })
  if ($cv.Count -eq 1 -and $cv[0].value -eq '"VIP"') { break }
  Start-Sleep -Milliseconds 1000
} while ((Get-Date) -lt $deadline)
$shipTier = @((Invoke-RestMethod -Method Post -Uri "$CamundaUrl/v2/variables/search" -ContentType "application/json" -Body (@{ filter = @{ name = "customerTier"; processInstanceKey = "$($shipScope.processInstanceKey)" } } | ConvertTo-Json -Depth 4)).items | ForEach-Object { $_ })
Check "Camunda has the new value, only in that scope: the shipping instance keeps its own copy" ($cv.Count -eq 1 -and $cv[0].value -eq '"VIP"' -and $shipTier.Count -eq 1 -and $shipTier[0].value -eq '"STANDARD"')
Check "refused: orderId 400, text without quotes 400, a new variable 404, an ended scope 409" ((Set-Variable36 $varOrder $rootScope.scopeKey "orderId" '"ORD-X"') -eq 400 -and (Set-Variable36 $varOrder $rootScope.scopeKey "customerTier" 'VIP') -eq 400 -and (Set-Variable36 $varOrder $rootScope.scopeKey "brandNew" '1') -eq 404 -and (Set-Variable36 $varOrder $itemScope.scopeKey "item" '{"sku": "SKU-2", "quantity": 1}') -eq 409)
$log = (Invoke-RestMethod -Uri "$BaseUrl/ops/log?limit=50" -Headers $auth).entries
Check "the change is in the operator log, with old and new value" (@($log | Where-Object { $_.orderId -eq $varOrder -and $_.action -eq "SET_VARIABLE" -and $_.detail -like '*customerTier*"STANDARD"*"VIP"*' }).Count -eq 1)
Post-Action $varOrder "delivery-confirmed"
$o = Wait-Order $varOrder { param($o) $o.order.status -eq "COMPLETED" }
Check "after the order completed, nothing can be changed any more: 409" ($o.order.status -eq "COMPLETED" -and (Set-Variable36 $varOrder $rootScope.scopeKey "customerTier" '"STANDARD"') -eq 409)

Write-Host "`n37. The path of an order on its diagram (element instances, sequence flows taken)"
$pathOrder = New-Order @{ customerEmail = "path-$(Get-Random -Maximum 99999999)@example.com"; amount = 40; items = $item }
$o = Wait-Order $pathOrder { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" }
$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
do {
  $pa = Invoke-RestMethod -Uri "$BaseUrl/orders/$pathOrder/path" -Headers $auth
  if ($pa.available -and @($pa.instances).Count -ge 2 -and @($pa.steps | Where-Object { $_.elementId -eq "CallActivity_ShipAndDeliver" -and $_.active -eq 1 }).Count -eq 1) { break }
  Start-Sleep -Milliseconds 1000
} while ((Get-Date) -lt $deadline)
$reserve = @($pa.steps | Where-Object { $_.elementId -eq "Task_ReserveStock" })[0]
Check "order path: now at the call activity, stock reserved, flows taken from the start event on" ($pa.processId -eq "order-process" -and $pa.state -eq "ACTIVE" -and @($pa.steps | Where-Object { $_.active -gt 0 }).Count -eq 1 -and $reserve.completed -ge 1 -and @($pa.flows) -contains "Flow_Start_Register") "steps=$(@($pa.steps).Count) flows=$(@($pa.flows).Count)"
$xml = (Invoke-WebRequest -Uri "$BaseUrl/ops/diagrams/$($pa.processDefinitionKey)" -Headers $auth -UseBasicParsing).Content
$missing = @($pa.flows | Where-Object { $xml -notmatch "id=`"$_`"" }) + @($pa.steps | Where-Object { $xml -notmatch "id=`"$($_.elementId)`"" } | ForEach-Object { $_.elementId })
Check "the diagram is the BPMN of the version the order runs on: every element and flow of the path is in it" ($xml -match '<bpmn:process id="order-process"' -and $missing.Count -eq 0) "missing: $($missing -join ', ')"
$ship = @($pa.instances | Where-Object { $_.processId -eq "shipping-process" })[0]
$ps = Invoke-RestMethod -Uri "$BaseUrl/orders/$pathOrder/path?instance=$($ship.processInstanceKey)" -Headers $auth
Check "the shipping instance's path: shipped, waiting at the receive task" ($ship.depth -eq 1 -and $ps.processId -eq "shipping-process" -and @($ps.steps | Where-Object { $_.elementId -eq "ReceiveTask_AwaitDelivery" -and $_.active -eq 1 }).Count -eq 1 -and @($ps.flows).Count -ge 2)
Check "an instance of another order: not drawn; an unknown diagram: 404" (-not (Invoke-RestMethod -Uri "$BaseUrl/orders/$pathOrder/path?instance=1" -Headers $auth).available -and (Get-StatusCode GET "$BaseUrl/ops/diagrams/1") -eq 404)
Post-Action $pathOrder "delivery-confirmed"
$o = Wait-Order $pathOrder { param($o) $o.order.status -eq "COMPLETED" }
$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
do {
  $pc = Invoke-RestMethod -Uri "$BaseUrl/orders/$pathOrder/path" -Headers $auth
  if ($pc.state -eq "COMPLETED" -and @($pc.steps | Where-Object { $_.active -gt 0 }).Count -eq 0 -and @($pc.steps | Where-Object { $_.elementId -eq "End_Completed" -and $_.completed -ge 1 }).Count -eq 1) { break }
  Start-Sleep -Milliseconds 1000
} while ((Get-Date) -lt $deadline)
Check "completed: nothing active, it ended at an end event, more flows taken than before" ($pc.state -eq "COMPLETED" -and @($pc.steps | Where-Object { $_.active -gt 0 }).Count -eq 0 -and @($pc.steps | Where-Object { $_.type -eq "END_EVENT" -and $_.completed -ge 1 }).Count -ge 1 -and @($pc.flows).Count -gt @($pa.flows).Count)

Write-Host "`n38. Cycle times (how long instances take, by outcome, and where the time goes)"
$ct = Invoke-RestMethod -Uri "$BaseUrl/ops/cycle-times/order-process?window=DAY&targetMinutes=43200" -Headers $auth
$st = $ct.stats
Check "completed orders of the last 24 hours, with percentiles in order (p50 <= p90 <= p95 <= longest)" ($ct.completed -ge 1 -and $st.measured -ge 1 -and $st.p50Ms -le $st.p90Ms -and $st.p90Ms -le $st.p95Ms -and $st.p95Ms -le $st.maxMs)
$distSum = ($ct.distribution | ForEach-Object { $_.count } | Measure-Object -Sum).Sum
$outSum = ($ct.outcomes | ForEach-Object { $_.count } | Measure-Object -Sum).Sum
Check "every measured order is in the distribution once, and in one outcome (the end event it finished at)" ($distSum -eq $st.measured -and $outSum -eq $st.measured -and @($ct.outcomes | Where-Object { $_.name -eq "Order completed" -and $_.endEvent }).Count -eq 1) "dist=$distSum outcomes=$outSum measured=$($st.measured)"
Check "a 30-day target: every order within it" ($ct.withinTarget -eq $st.measured)
$reg = @($ct.steps | Where-Object { $_.elementId -eq "Task_RegisterOrder" })[0]
$camRunning = (Invoke-RestMethod -Method Post -Uri "$CamundaUrl/v2/process-instances/search" -ContentType "application/json" -Body '{"filter": {"processDefinitionId": "order-process", "state": "ACTIVE"}, "page": {"limit": 1}}').page.totalItems
Check "steps measured (Register order among them), running orders as Camunda counts them, oldest first" ($reg.count -ge 1 -and $reg.p50Ms -le $reg.maxMs -and [math]::Abs($ct.running - $camRunning) -le 5 -and (@($ct.oldestRunning).Count -lt 2 -or $ct.oldestRunning[0].durationMs -ge $ct.oldestRunning[-1].durationMs)) "running=$($ct.running) camunda=$camRunning"
$cs = Invoke-RestMethod -Uri "$BaseUrl/ops/cycle-times/shipping-process?window=WEEK" -Headers $auth
Check "shipping-process: delivered shipments, waiting for the confirmation is a step" ($cs.completed -ge 1 -and @($cs.outcomes | Where-Object { $_.name -eq "Delivered" }).Count -eq 1 -and @($cs.steps | Where-Object { $_.elementId -eq "ReceiveTask_AwaitDelivery" }).Count -eq 1)
Check "cycle times: unknown process 404, unknown window 400, target 0 400" ((Get-StatusCode GET "$BaseUrl/ops/cycle-times/nope") -eq 404 -and (Get-StatusCode GET "$BaseUrl/ops/cycle-times/order-process?window=YEAR") -eq 400 -and (Get-StatusCode GET "$BaseUrl/ops/cycle-times/order-process?targetMinutes=0") -eq 400)

Write-Host "`n39. Customer messages (the outbox: one message per job, the job key as deduplication id)"
$nbEmail = "outbox-$(Get-Random -Maximum 99999999)@example.com"
$nbOrder = New-Order @{ customerEmail = $nbEmail; amount = 40; items = $item }
Wait-Order $nbOrder { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
$nbBefore = (Invoke-WebRequest -UseBasicParsing -Uri "$BaseUrl/orders/$nbOrder/notifications" -Headers $auth).Content
Check "nothing sent while the order is on its way" ($nbBefore.Trim() -eq "[]") "got $nbBefore"
Post-Action $nbOrder "delivery-confirmed"
Wait-Order $nbOrder { param($o) $o.order.status -eq "COMPLETED" } | Out-Null
$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
do { $nb = @(Invoke-RestMethod -Uri "$BaseUrl/orders/$nbOrder/notifications" -Headers $auth | Where-Object { $_ }); if ($nb.Count -ge 1) { break }; Start-Sleep -Milliseconds 500 } while ((Get-Date) -lt $deadline)
$m = $nb[0]
Check "delivered: one message, ORDER_COMPLETED, to the customer's address, from the Notify customer job" ($nb.Count -eq 1 -and $m.template -eq "ORDER_COMPLETED" -and $m.recipient -eq $nbEmail -and $m.text -like "*$nbOrder*" -and $m.jobKey -gt 0 -and $m.jobType -eq "notify-customer" -and $m.elementId -eq "Task_NotifyCompleted" -and $m.duplicates -eq 0) "count=$($nb.Count) template=$($m.template) element=$($m.elementId)"
$ov = Invoke-RestMethod -Uri "$BaseUrl/notifications?subjectType=ORDER&template=ORDER_COMPLETED&limit=200" -Headers $auth
$tplSum = ($ov.templates | ForEach-Object { $_.sent } | Measure-Object -Sum).Sum
Check "the outbox lists it under ORDER_COMPLETED, and the counts add up" (@($ov.latest | Where-Object { $_.notificationId -eq $m.notificationId }).Count -eq 1 -and @($ov.latest | Where-Object { $_.template -ne "ORDER_COMPLETED" }).Count -eq 0 -and $tplSum -eq $ov.sent) "sum=$tplSum sent=$($ov.sent)"
$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
do {
  $jobState = @((Invoke-RestMethod -Method Post -Uri "$CamundaUrl/v2/jobs/search" -ContentType "application/json" -Body (@{ filter = @{ jobKey = "$($m.jobKey)" } } | ConvertTo-Json)).items | Where-Object { $_ })
  if ($jobState.Count -eq 1 -and $jobState[0].state -eq "COMPLETED") { break }
  Start-Sleep -Milliseconds 500
} while ((Get-Date) -lt $deadline)
Check "the message's job key is the Notify customer job Camunda completed" (@($jobState).Count -eq 1 -and $jobState[0].state -eq "COMPLETED" -and $jobState[0].elementId -eq "Task_NotifyCompleted") "state=$($jobState[0].state)"
Check "outbox: unknown subject type 400, limit 201 400, unknown order 404" ((Get-StatusCode GET "$BaseUrl/notifications?subjectType=PARCEL") -eq 400 -and (Get-StatusCode GET "$BaseUrl/notifications?limit=201") -eq 400 -and (Get-StatusCode GET "$BaseUrl/orders/ORD-NOPE0000/notifications") -eq 404)

Write-Host "`n40. Cluster (topology, status, usage, client settings)"
$cl = Invoke-RestMethod -Uri "$BaseUrl/ops/cluster" -Headers $auth
$topo = Invoke-RestMethod -Uri "$CamundaUrl/v2/topology"
Check "the cluster answers and is UP" ($cl.reachable -and $cl.status -eq "UP" -and $cl.latencyMs -ge 0)
Check "brokers and partitions as Camunda's topology reports them, every partition with a leader" ($cl.gatewayVersion -eq $topo.gatewayVersion -and @($cl.brokers).Count -eq @($topo.brokers).Count -and @($cl.partitions).Count -eq $topo.partitionsCount -and @($cl.partitions | Where-Object { $null -eq $_.leaderNodeId }).Count -eq 0) "partitions=$(@($cl.partitions).Count) of $($topo.partitionsCount)"
$u = @{}; $cl.usage | ForEach-Object { $u[$_.period] = $_ }
Check "usage: today <= last 7 days <= last 30 days, and process instances were started" ($u.Count -eq 3 -and $u["TODAY"].processInstances -le $u["LAST_7_DAYS"].processInstances -and $u["LAST_7_DAYS"].processInstances -le $u["LAST_30_DAYS"].processInstances -and $u["LAST_30_DAYS"].processInstances -ge 1)
$gwMinor = ($topo.gatewayVersion -split '\.')[0..1] -join '.'
Check "the app's client: same minor version as the cluster, the REST address it uses" ($cl.client.version -like "$gwMinor.*" -and $cl.client.restAddress -eq $CamundaUrl -and $cl.client.maxJobsActive -ge 1 -and @($cl.warnings | Where-Object { $_.level -ne "info" }).Count -eq 0) "client=$($cl.client.version) rest=$($cl.client.restAddress)"
Check "cluster: needs the API user (401 without)" ((Get-StatusCode GET "$BaseUrl/ops/cluster" $null @{}) -eq 401)

Write-Host "`n41. Find instances by a variable's value"
$fdTag = "find-$(Get-Random -Maximum 99999999)"
$fdEmail = "$fdTag@example.com"
$fdOrder = New-Order @{ customerEmail = $fdEmail; amount = 40; items = $item }
Wait-Order $fdOrder { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
$enc = [uri]::EscapeDataString($fdEmail)
$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
do { $fd = Invoke-RestMethod -Uri "$BaseUrl/ops/find?name=customerEmail&value=$enc" -Headers $auth; if ($fd.instancesMatched -ge 2) { break }; Start-Sleep -Milliseconds 500 } while ((Get-Date) -lt $deadline)
$fdShip = @($fd.instances | Where-Object { $_.processId -eq "shipping-process" })[0]
Check "customerEmail is the order's address: its order-process and the shipping-process it called, both running, both about the order" ($fd.instancesMatched -eq 2 -and @($fd.instances | Where-Object { $_.state -eq "ACTIVE" -and $_.subjectType -eq "ORDER" -and $_.subjectId -eq $fdOrder }).Count -eq 2 -and $fdShip.parentProcessInstanceKey -and @($fd.instances | Where-Object { $_.hits[0].name -eq "customerEmail" -and $_.hits[0].value -eq "`"$fdEmail`"" }).Count -eq 2) "matched=$($fd.instancesMatched)"
$fc = Invoke-RestMethod -Uri "$BaseUrl/ops/find?value=$fdTag&match=CONTAINS" -Headers $auth
Check "any variable containing part of it finds the same two instances" ($fc.searchedValue -eq "*$fdTag*" -and @($fc.instances | Where-Object { $_.subjectId -eq $fdOrder }).Count -eq 2 -and $fc.instancesMatched -eq 2) "matched=$($fc.instancesMatched)"
$fs = Invoke-RestMethod -Uri "$BaseUrl/ops/find?name=customerEmail&value=$enc&processId=shipping-process" -Headers $auth
$fx = Invoke-RestMethod -Uri "$BaseUrl/ops/find?name=customerEmail&value=$enc&state=COMPLETED" -Headers $auth
Check "filters: only the shipping instance for shipping-process, none completed yet" ($fs.instancesMatched -eq 1 -and $fs.instances[0].processId -eq "shipping-process" -and $fx.instancesMatched -eq 0)
Post-Action $fdOrder "delivery-confirmed"
Wait-Order $fdOrder { param($o) $o.order.status -eq "COMPLETED" } | Out-Null
$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
do { $fx = Invoke-RestMethod -Uri "$BaseUrl/ops/find?name=customerEmail&value=$enc&state=COMPLETED" -Headers $auth; if ($fx.instancesMatched -ge 2) { break }; Start-Sleep -Milliseconds 500 } while ((Get-Date) -lt $deadline)
Check "delivered: both instances found as completed, the variables still searchable" ($fx.instancesMatched -eq 2 -and @($fx.instances | Where-Object { $_.endDate }).Count -eq 2)
$fn = Invoke-RestMethod -Uri "$BaseUrl/ops/find?name=amount&value=40&processId=order-process&limit=1" -Headers $auth
Check "a number matches as a number (amount 40), with the total count beyond the limit" ($fn.searchedValue -eq "40" -and $fn.instancesMatched -ge 1 -and @($fn.instances).Count -eq 1)
Check "find: no value 400, bad name 400, unknown process 400, limit 101 400" ((Get-StatusCode GET "$BaseUrl/ops/find") -eq 400 -and (Get-StatusCode GET "$BaseUrl/ops/find?value=x&name=1x") -eq 400 -and (Get-StatusCode GET "$BaseUrl/ops/find?value=x&processId=nope") -eq 400 -and (Get-StatusCode GET "$BaseUrl/ops/find?value=x&limit=101") -eq 400)

Write-Host "`n42. What changed between process versions"
$vcDefs = @((Invoke-RestMethod -Method Post -Uri "$CamundaUrl/v2/process-definitions/search" -ContentType "application/json" -Body '{"filter": {"processDefinitionId": "order-process"}, "page": {"limit": 500}}').items | Sort-Object { [int]$_.version })
if ($vcDefs.Count -lt 2) {
  Check "only one version of order-process: nothing to compare (400)" ((Get-StatusCode GET "$BaseUrl/ops/processes/order-process/changes") -eq 400)
} else {
  $vcLast = $vcDefs[-1]; $vcPrev = $vcDefs[-2]
  $vc = Invoke-RestMethod -Uri "$BaseUrl/ops/processes/order-process/changes" -Headers $auth
  Check "by default the newest version against the one before, with every version listed" ($vc.to.version -eq $vcLast.version -and $vc.from.version -eq $vcPrev.version -and @($vc.versions).Count -eq $vcDefs.Count) "from=$($vc.from.version) to=$($vc.to.version)"
  $xa = Invoke-RestMethod -Uri "$CamundaUrl/v2/process-definitions/$($vcPrev.processDefinitionKey)/xml"
  $xb = Invoke-RestMethod -Uri "$CamundaUrl/v2/process-definitions/$($vcLast.processDefinitionKey)/xml"
  $same = ($xa.OuterXml -eq $xb.OuterXml)
  Check "'identical' when Camunda's two BPMN documents are the same, and then no change is listed" ($vc.identical -eq $same -and (-not $vc.identical -or (-not $vc.behaviourChanged -and @($vc.added).Count -eq 0 -and @($vc.changed).Count -eq 0))) "identical=$($vc.identical) same=$same"
  $vcFirst = $vcDefs[0]
  $fw = Invoke-RestMethod -Uri "$BaseUrl/ops/processes/order-process/changes?from=$($vcFirst.version)&to=$($vcLast.version)" -Headers $auth
  $bw = Invoke-RestMethod -Uri "$BaseUrl/ops/processes/order-process/changes?from=$($vcLast.version)&to=$($vcFirst.version)" -Headers $auth
  $addF = (@($fw.added | ForEach-Object { $_.elementId }) | Sort-Object) -join ","
  $remB = (@($bw.removed | ForEach-Object { $_.elementId }) | Sort-Object) -join ","
  Check "first -> newest and back: what was added one way is removed the other way, same changed elements" ($addF -eq $remB -and @($fw.changed).Count -eq @($bw.changed).Count -and @($fw.flowsAdded).Count -eq @($bw.flowsRemoved).Count) "added=$(@($fw.added).Count) removed back=$(@($bw.removed).Count)"
  $camRun = (Invoke-RestMethod -Method Post -Uri "$CamundaUrl/v2/process-instances/search" -ContentType "application/json" -Body (@{ filter = @{ processDefinitionKey = "$($vcFirst.processDefinitionKey)"; state = "ACTIVE" }; page = @{ limit = 1 } } | ConvertTo-Json)).page.totalItems
  Check "the impact counts the instances running on the older version, as Camunda does" ($fw.impact.running -eq $camRun -and $fw.impact.activeAtBlocked -eq (@($fw.impact.blocked | ForEach-Object { $_.active }) | Measure-Object -Sum).Sum) "running=$($fw.impact.running) camunda=$camRun"
  Check "versions: the same twice 400, a version that doesn't exist 404" ((Get-StatusCode GET "$BaseUrl/ops/processes/order-process/changes?from=$($vcLast.version)&to=$($vcLast.version)") -eq 400 -and (Get-StatusCode GET "$BaseUrl/ops/processes/order-process/changes?from=99999") -eq 404)
}
$sc = Invoke-RestMethod -Uri "$BaseUrl/ops/processes/shipping-process/changes?from=1" -Headers $auth -ErrorAction SilentlyContinue
Check "an unknown process 404; shipping-process compares too" ((Get-StatusCode GET "$BaseUrl/ops/processes/nope/changes") -eq 404 -and ($null -eq $sc -or $sc.processId -eq "shipping-process"))

Write-Host "`n43. Timers (worked out from the BPMN and the running instances)"
$tmOrder = New-Order @{ customerEmail = "timers-$(Get-Random -Maximum 99999999)@example.com"; amount = 40; items = $item }
Wait-Order $tmOrder { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
do { $tm = @(Invoke-RestMethod -Uri "$BaseUrl/orders/$tmOrder/timers" -Headers $auth | Where-Object { $_ }); if ($tm.Count -ge 1 -and $tm[0].subjectId) { break }; Start-Sleep -Milliseconds 500 } while ((Get-Date) -lt $deadline)
$t = $tm[0]
Check "the order waits for its delivery: one timer, the shipping instance's 10-minute check, waiting" ($tm.Count -eq 1 -and $t.processId -eq "shipping-process" -and $t.elementId -eq "Boundary_DeliveryOverdue" -and $t.kind -eq "BOUNDARY" -and -not $t.interrupting -and $t.waitsOn -eq "ReceiveTask_AwaitDelivery" -and $t.value -eq "PT10M" -and $t.status -eq "WAITING" -and $t.subjectId -eq $tmOrder) "count=$($tm.Count) p=$($t.processId -eq "shipping-process") e=$($t.elementId -eq "Boundary_DeliveryOverdue") k=$($t.kind -eq "BOUNDARY") i=$(-not $t.interrupting) w=$($t.waitsOn -eq "ReceiveTask_AwaitDelivery") v=$($t.value -eq "PT10M") s=$($t.status -eq "WAITING") subj=[$($t.subjectId)] order=[$tmOrder]"
$ei = (Invoke-RestMethod -Method Post -Uri "$CamundaUrl/v2/element-instances/search" -ContentType "application/json" -Body (@{ filter = @{ processInstanceKey = "$($t.processInstanceKey)"; elementId = "ReceiveTask_AwaitDelivery"; state = "ACTIVE" } } | ConvertTo-Json)).items[0]
$since = [DateTimeOffset]::Parse($t.waitingSince); $due = [DateTimeOffset]::Parse($t.dueAt)
Check "it waits since the receive task became active (Camunda's element instance) and fires 10 minutes later" ($ei -and [math]::Abs(($since - [DateTimeOffset]::Parse($ei.startDate)).TotalSeconds) -lt 1 -and [math]::Abs(($due - $since).TotalMinutes - 10) -lt 0.01) "since=$($t.waitingSince) element=$($ei.startDate)"
$to = Invoke-RestMethod -Uri "$BaseUrl/ops/timers" -Headers $auth
$g = @($to.groups | Where-Object { $_.processId -eq "shipping-process" -and $_.elementId -eq "Boundary_DeliveryOverdue" })[0]
$sum = ($to.groups | ForEach-Object { $_.count } | Measure-Object -Sum).Sum
Check "the overview counts the delivery check among all timers, and the groups add up" ($g -and $g.count -ge 1 -and $g.byStatus.WAITING -ge 1 -and $g.nextDueAt -and $sum -eq $to.total -and $to.dueWithinHour -le $to.total) "group=$($g.count) total=$($to.total) sum=$sum"
Check "next to fire: sorted by due time" (@($to.next).Count -lt 2 -or (@($to.next | Where-Object { $_.dueAt }) | ForEach-Object { [DateTimeOffset]::Parse($_.dueAt) } | Sort-Object | Select-Object -First 1) -eq [DateTimeOffset]::Parse(@($to.next | Where-Object { $_.dueAt })[0].dueAt))
Post-Action $tmOrder "delivery-confirmed"
Wait-Order $tmOrder { param($o) $o.order.status -eq "COMPLETED" } | Out-Null
$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
do { $tmAfter = (Invoke-WebRequest -UseBasicParsing -Uri "$BaseUrl/orders/$tmOrder/timers" -Headers $auth).Content; if ($tmAfter.Trim() -eq "[]") { break }; Start-Sleep -Milliseconds 500 } while ((Get-Date) -lt $deadline)
Check "delivered: no timer left; unknown order 404" ($tmAfter.Trim() -eq "[]" -and (Get-StatusCode GET "$BaseUrl/orders/ORD-NOPE0000/timers") -eq 404) "got $tmAfter"

Write-Host "`n44. Move an order to another step (process instance modification)"
$mvOrder = New-Order @{ customerEmail = "move-$(Get-Random -Maximum 99999999)@example.com"; amount = 40; items = $item }
Wait-Order $mvOrder { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
$mo = Invoke-RestMethod -Uri "$BaseUrl/orders/$mvOrder/modify" -Headers $auth
$ship = @($mo.instances | Where-Object { -not $_.root })[0]
Check "the order's instances: order-process first, then the shipping instance it called; the order waits in the call activity" ($mo.available -and $mo.processId -eq "order-process" -and @($mo.instances)[0].root -and $ship.processId -eq "shipping-process" -and @($mo.active | Where-Object { $_.elementId -eq "CallActivity_ShipAndDeliver" }).Count -eq 1) "instances=$(@($mo.instances).Count) active=$(@($mo.active | ForEach-Object { $_.elementId }) -join ',')"
$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
do { $ms = Invoke-RestMethod -Uri "$BaseUrl/orders/$mvOrder/modify?instance=$($ship.processInstanceKey)" -Headers $auth; $wait = @($ms.active | Where-Object { $_.elementId -eq "ReceiveTask_AwaitDelivery" })[0]; if ($wait) { break }; Start-Sleep -Milliseconds 500 } while ((Get-Date) -lt $deadline)
$targetIds = @($ms.targets | ForEach-Object { $_.elementId })
Check "the shipping instance waits for delivery; it can be moved to its tasks and end events, not to its start or boundary events" ($wait -and $targetIds -contains "Task_ShipOrder" -and $targetIds -contains "End_Delivered" -and $targetIds -notcontains "StartEvent_1" -and $targetIds -notcontains "Boundary_DeliveryOverdue") "targets=$($targetIds -join ',')"
$bad1 = Get-StatusCode POST "$BaseUrl/orders/$mvOrder/modify" (@{ instanceKey = $ship.processInstanceKey; activate = "StartEvent_1" } | ConvertTo-Json)
$bad2 = Get-StatusCode POST "$BaseUrl/orders/$mvOrder/modify" (@{ instanceKey = $ship.processInstanceKey; activate = "Task_ShipOrder"; terminate = @(1) } | ConvertTo-Json)
$bad3 = Get-StatusCode POST "$BaseUrl/orders/$mvOrder/modify" (@{ instanceKey = $ship.processInstanceKey; activate = "Task_ShipOrder"; variables = "[1]" } | ConvertTo-Json)
$bad4 = Get-StatusCode POST "$BaseUrl/orders/$mvOrder/modify" (@{ instanceKey = 1; activate = "Task_ShipOrder" } | ConvertTo-Json)
Check "refused before Camunda: a start event, a step that isn't active, variables that aren't an object, another order's instance" ($bad1 -eq 400 -and $bad2 -eq 400 -and $bad3 -eq 400 -and $bad4 -eq 404) "$bad1 $bad2 $bad3 $bad4"
$moved = Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders/$mvOrder/modify" -Headers $auth -ContentType "application/json" -Body (@{ instanceKey = $ship.processInstanceKey; activate = "Task_ShipOrder"; terminate = @($wait.elementInstanceKey); variables = '{"shipNote": "re-shipped by e2e"}' } | ConvertTo-Json)
Check "moved: wait for delivery ended, ship order started" ($moved.activated -eq "Task_ShipOrder" -and @($moved.terminated).Count -eq 1 -and $moved.variables -eq 1 -and $moved.message -like '*"Wait for delivery confirmation"*"Ship order"*shipNote*') "$($moved.message)"
$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
do {
  $shipped = (Invoke-RestMethod -Method Post -Uri "$CamundaUrl/v2/element-instances/search" -ContentType "application/json" -Body (@{ filter = @{ processInstanceKey = "$($ship.processInstanceKey)"; elementId = "Task_ShipOrder"; state = "COMPLETED" } } | ConvertTo-Json)).page.totalItems
  $again = @((Invoke-RestMethod -Uri "$BaseUrl/orders/$mvOrder/modify?instance=$($ship.processInstanceKey)" -Headers $auth).active | Where-Object { $_.elementId -eq "ReceiveTask_AwaitDelivery" -and $_.elementInstanceKey -ne $wait.elementInstanceKey })
  if ($shipped -ge 2 -and $again.Count -eq 1) { break }; Start-Sleep -Milliseconds 500
} while ((Get-Date) -lt $deadline)
Check "the shipping worker ran again and the parcel waits for delivery once more (a new element instance)" ($shipped -ge 2 -and $again.Count -eq 1) "shipped=$shipped waiting=$($again.Count)"
$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
do { $note = @((Invoke-RestMethod -Method Post -Uri "$CamundaUrl/v2/variables/search" -ContentType "application/json" -Body (@{ filter = @{ processInstanceKey = "$($ship.processInstanceKey)"; name = "shipNote" } } | ConvertTo-Json)).items); if ($note.Count -ge 1) { break }; Start-Sleep -Milliseconds 500 } while ((Get-Date) -lt $deadline)
Check "the variable was set in the shipping instance's scope" ($note.Count -ge 1 -and $note[0].value -eq '"re-shipped by e2e"' -and "$($note[0].scopeKey)" -eq "$($ship.processInstanceKey)") "note=$($note | ConvertTo-Json -Compress)"
$log = (Invoke-RestMethod -Uri "$BaseUrl/ops/log?limit=50" -Headers $auth).entries
Check "the move is in the operator log" (@($log | Where-Object { $_.orderId -eq $mvOrder -and $_.action -eq "MOVE_TOKEN" -and $_.operator -eq "api" }).Count -eq 1)
Post-Action $mvOrder "delivery-confirmed"
$done = Wait-Order $mvOrder { param($o) $o.order.status -eq "COMPLETED" }
Check "the order completes after the move; unknown order 404" ($done.order.status -eq "COMPLETED" -and (Get-StatusCode GET "$BaseUrl/orders/ORD-NOPE0000/modify") -eq 404)

Write-Host "`n45. Waiting longer than usual (element instance search)"
$swOrder = New-Order @{ customerEmail = "slow-$(Get-Random -Maximum 99999999)@example.com"; amount = 40; items = $item }
Wait-Order $swOrder { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
Start-Sleep -Seconds 16   # past the 15-second cache, so the order is counted
$sw = Invoke-RestMethod -Uri "$BaseUrl/ops/slow-steps?factor=2.5" -Headers $auth
$groups = @($sw.groups)
$sumActive = ($groups | ForEach-Object { $_.active } | Measure-Object -Sum).Sum
$sumSlow = ($groups | ForEach-Object { $_.slow } | Measure-Object -Sum).Sum
$sumNoBase = ($groups | Where-Object { $null -eq $_.thresholdMs } | ForEach-Object { $_.active } | Measure-Object -Sum).Sum
if ($null -eq $sumNoBase) { $sumNoBase = 0 }
Check "the groups add up: instances in a step, waiting longer than usual, without baseline" ($sw.factor -eq 2.5 -and $sumActive -eq $sw.active -and $sumSlow -eq $sw.slow -and $sumNoBase -eq $sw.withoutBaseline -and $sw.minWaitMs -eq 60000) "active=$($sw.active)/$sumActive slow=$($sw.slow)/$sumSlow nobase=$($sw.withoutBaseline)/$sumNoBase"
$badThreshold = @($groups | Where-Object { $null -ne $_.thresholdMs -and $_.thresholdMs -ne [math]::Max(60000, [math]::Round($_.p90Ms * 2.5)) })
Check "a step's limit is 2.5 x its 90th percentile, and at least a minute; fewer than 5 runs give no baseline" ($badThreshold.Count -eq 0 -and @($groups | Where-Object { $null -eq $_.thresholdMs -and $_.measured -ge 5 }).Count -eq 0) "bad=$($badThreshold | ConvertTo-Json -Compress)"
$wait = @($groups | Where-Object { $_.processId -eq "shipping-process" -and $_.elementId -eq "ReceiveTask_AwaitDelivery" })[0]
$camActive = (Invoke-RestMethod -Method Post -Uri "$CamundaUrl/v2/element-instances/search" -ContentType "application/json" -Body (@{ filter = @{ processDefinitionId = "shipping-process"; elementId = "ReceiveTask_AwaitDelivery"; state = "ACTIVE" }; page = @{ limit = 1 } } | ConvertTo-Json -Depth 4)).page.totalItems
Check "the delivery wait counts our order with the others, as many as Camunda has active there" ($wait -and $wait.active -ge 1 -and [math]::Abs($wait.active - $camActive) -le 2) "app=$($wait.active) camunda=$camActive"
$since = (Get-Date).ToUniversalTime().AddDays(-30).ToString("yyyy-MM-ddTHH:mm:ss.fffZ")
$runs = @((Invoke-RestMethod -Method Post -Uri "$CamundaUrl/v2/element-instances/search" -ContentType "application/json" -Body (@{ filter = @{ processDefinitionId = "shipping-process"; elementId = "ReceiveTask_AwaitDelivery"; state = "COMPLETED"; endDate = @{ '$gte' = $since } }; sort = @(@{ field = "endDate"; order = "DESC" }); page = @{ limit = 500 } } | ConvertTo-Json -Depth 5)).items | Where-Object { $_.startDate -and $_.endDate } | ForEach-Object { [long]([DateTimeOffset]::Parse($_.endDate) - [DateTimeOffset]::Parse($_.startDate)).TotalMilliseconds } | Sort-Object)
$p90 = if ($runs.Count -ge 5) { $runs[[math]::Max(0, [math]::Ceiling(0.9 * $runs.Count) - 1)] } else { $null }
Check "its usual time is the 90th percentile of the last 500 completed waits (worked out here from Camunda)" ($wait.measured -eq $runs.Count -and $wait.p90Ms -eq $p90) "app=$($wait.measured)/$($wait.p90Ms) here=$($runs.Count)/$p90"
$list = @($sw.waiting)
$thresholdOf = @{}; $groups | ForEach-Object { $thresholdOf["$($_.processId)|$($_.elementId)"] = $_.thresholdMs }
$sorted = $true; for ($i = 1; $i -lt $list.Count; $i++) { if ($list[$i].times -gt $list[$i - 1].times) { $sorted = $false } }
Check "the longest waits: each over its step's limit, furthest over first, at most 50" ($list.Count -le 50 -and $list.Count -eq [math]::Min(50, $sw.slow) -and $sorted -and @($list | Where-Object { $_.ageMs -le $thresholdOf["$($_.processId)|$($_.elementId)"] }).Count -eq 0)
$orderRows = @($list | Where-Object { $_.subjectType -eq "ORDER" })
$wrong = @($orderRows | Where-Object { ((Get-StatusCode GET "$BaseUrl/orders/$($_.subjectId)") -eq 200) -ne [bool]$_.inApp })
Check "an order's wait names the order, and says whether this app has it" ($wrong.Count -eq 0) "wrong=$(@($wrong | ForEach-Object { $_.subjectId }) -join ',')"
$sw10 = Invoke-RestMethod -Uri "$BaseUrl/ops/slow-steps?factor=10" -Headers $auth
Check "a bigger factor never counts more; a factor under 1.5 or over 10 is refused" ($sw10.slow -le $sw.slow -and (Get-StatusCode GET "$BaseUrl/ops/slow-steps?factor=1") -eq 400 -and (Get-StatusCode GET "$BaseUrl/ops/slow-steps?factor=11") -eq 400) "x2.5=$($sw.slow) x10=$($sw10.slow)"
Post-Action $swOrder "delivery-confirmed"
$done = Wait-Order $swOrder { param($o) $o.order.status -eq "COMPLETED" }
Check "the test order completes" ($done.order.status -eq "COMPLETED")

Write-Host "`n46. Incidents by cause (Camunda incident search)"
$icOrder = New-Order @{ customerEmail = "incidents-$(Get-Random -Maximum 99999999)@example.com"; amount = 40; items = $item; simulateShippingOutage = $true }
$deadline = (Get-Date).AddSeconds(120)
do {
  $icCand = @(Invoke-RestMethod -Uri "$BaseUrl/ops/bulk/candidates?kind=INCIDENT&limit=50" -Headers $auth | ForEach-Object { $_ } | Where-Object { $_.orderId -eq $icOrder -and $_.incidentIn -eq "shipping-process" })
  if ($icCand.Count -eq 0) { Start-Sleep -Seconds 2 }
} until ($icCand.Count -gt 0 -or (Get-Date) -gt $deadline)
Check "our order with a shipping outage has an incident in shipping-process" ($icCand.Count -eq 1)
Start-Sleep -Seconds 11   # past the 10-second cache
function Get-CamundaIncidents($filter) {
  $f = @{ state = "ACTIVE" }; $filter.Keys | ForEach-Object { $f[$_] = $filter[$_] }
  (Invoke-RestMethod -Method Post -Uri "$CamundaUrl/v2/incidents/search" -ContentType "application/json" -Body (@{ filter = $f; page = @{ limit = 1 } } | ConvertTo-Json -Depth 4)).page.totalItems
}
function Get-CamundaOutages {
  # Camunda's errorMessage filter doesn't match this message, so the messages are compared here
  @((Invoke-RestMethod -Method Post -Uri "$CamundaUrl/v2/incidents/search" -ContentType "application/json" -Body (@{ filter = @{ state = "ACTIVE"; processDefinitionId = "shipping-process"; elementId = "Task_ShipOrder"; errorType = "JOB_NO_RETRIES" }; page = @{ limit = 1000 } } | ConvertTo-Json -Depth 4)).items | Where-Object { $_.errorMessage.Trim() -eq "Shipping provider unavailable" }).Count
}
$ic = Invoke-RestMethod -Uri "$BaseUrl/ops/incidents" -Headers $auth
$camTotal = Get-CamundaIncidents @{}
$icGroups = @($ic.groups)
$icSum = ($icGroups | ForEach-Object { $_.count } | Measure-Object -Sum).Sum
$icSum24 = ($icGroups | ForEach-Object { $_.last24h } | Measure-Object -Sum).Sum
Check "every open incident is counted once, as many as Camunda has open" ($ic.total -eq $icSum -and $ic.last24h -eq $icSum24 -and [math]::Abs($ic.total - $camTotal) -le 1 -and -not $ic.truncated) "app=$($ic.total) groups=$icSum camunda=$camTotal"
$icSorted = $true; for ($i = 1; $i -lt $icGroups.Count; $i++) { if ($icGroups[$i].count -gt $icGroups[$i - 1].count) { $icSorted = $false } }
Check "most incidents first; a cause is one line with no ids, keys or stack trace in it" ($icSorted -and @($icGroups | Where-Object { $_.cause -match '\d{4,}' -or $_.cause -match "`n" -or $_.cause -match '\b[A-Z]{2,8}-[0-9A-Z]*\d[0-9A-Z]*\b' }).Count -eq 0 -and @($icGroups | Select-Object -ExpandProperty id -Unique).Count -eq $icGroups.Count)
$icOut = @($icGroups | Where-Object { $_.processId -eq "shipping-process" -and $_.elementId -eq "Task_ShipOrder" -and $_.errorType -eq "JOB_NO_RETRIES" -and $_.cause -eq "Shipping provider unavailable" })[0]
$camOut = Get-CamundaOutages
Check "the shipping outage is one cause, named after its step, with as many incidents as Camunda finds for that message" ($icOut -and $icOut.elementName -eq "Ship order" -and [math]::Abs($icOut.count - $camOut) -le 1 -and $icOut.last24h -ge 1 -and $icOut.versions.Count -ge 1) "app=$($icOut.count) camunda=$camOut"
$badLists = @($icGroups | Where-Object { $_.subjects.Count -gt 20 -or ($_.subjects.Count + $_.moreSubjects) -ne $_.count -or $_.retryOrderIds.Count -gt 50 -or $_.retryOrderIds.Count -ne [math]::Min(50, $_.ordersInApp) })
$icOld = @($icOut.subjects | ForEach-Object { [DateTimeOffset]::Parse($_.created) })
$icOldSorted = $true; for ($i = 1; $i -lt $icOld.Count; $i++) { if ($icOld[$i] -lt $icOld[$i - 1]) { $icOldSorted = $false } }
Check "each cause lists its oldest 20 instances and counts the rest; at most 50 orders to retry" ($badLists.Count -eq 0 -and $icOldSorted)
$icRetry = @($icOut.retryOrderIds | Select-Object -First 10)
$icMissing = @($icRetry | Where-Object { (Get-StatusCode GET "$BaseUrl/orders/$_") -ne 200 })
$icNamed = @($icOut.subjects | Where-Object { $_.type -eq "ORDER" -and $_.inApp } | Select-Object -First 5)
$icNamedWrong = @($icNamed | Where-Object { (Get-StatusCode GET "$BaseUrl/orders/$($_.id)") -ne 200 })
Check "the orders offered for retry are this app's orders" ($icMissing.Count -eq 0 -and $icNamedWrong.Count -eq 0) "missing=$($icMissing -join ',') wrong=$(@($icNamedWrong | ForEach-Object { $_.id }) -join ',')"
$before = $icOut.count
$icRes = Invoke-RestMethod -Method Post -Uri "$BaseUrl/ops/bulk" -Headers $auth -ContentType "application/json" -Body (@{ action = "RETRY_INCIDENTS"; orderIds = @($icOrder) } | ConvertTo-Json)
$icBatch = @($icRes.batches)
$icDone = $null
if ($icBatch.Count -eq 1) {
  $dl = (Get-Date).AddSeconds($TimeoutSeconds)
  do {
    try { $icDone = Invoke-RestMethod -Uri "$BaseUrl/ops/bulk/$($icBatch[0].batchOperationKey)" -Headers $auth } catch { }
    if ($icDone.state -in @("COMPLETED", "PARTIALLY_COMPLETED", "FAILED", "CANCELED")) { break }
    Start-Sleep -Seconds 1
  } while ((Get-Date) -lt $dl)
}
$icShipped = Wait-Order $icOrder { param($o) $o.order.trackingNumber }
Check "the retry the panel offers (a bulk action) resolves our order's incident and it ships" ($icBatch.Count -eq 1 -and $icBatch[0].total -eq 1 -and $icDone.state -eq "COMPLETED" -and $icShipped.order.trackingNumber -like "TRK-*")
Start-Sleep -Seconds 11
$ic2 = Invoke-RestMethod -Uri "$BaseUrl/ops/incidents" -Headers $auth
$icOut2 = @($ic2.groups | Where-Object { $_.processId -eq "shipping-process" -and $_.elementId -eq "Task_ShipOrder" -and $_.cause -eq "Shipping provider unavailable" })
$after = if ($icOut2.Count) { $icOut2[0].count } else { 0 }
$camOut2 = Get-CamundaOutages
Check "after the retry the cause has one incident fewer, like Camunda" ($after -eq $before - 1 -and [math]::Abs($after - $camOut2) -le 1) "before=$before after=$after camunda=$camOut2"
Post-Action $icOrder "delivery-confirmed"
$icFinal = Wait-Order $icOrder { param($o) $o.order.status -eq "COMPLETED" }
Check "the test order completes" ($icFinal.order.status -eq "COMPLETED")

Write-Host "`n47. Order export (CSV)"
$exTag = "export-$(Get-Random -Maximum 99999999)"
$ex1 = New-Order @{ customerEmail = "$exTag@example.com"; amount = 40; items = $item }
$ex2 = New-Order @{ customerEmail = "$exTag@example.com"; amount = 55.5; items = $item }
Wait-Order $ex1 { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
Wait-Order $ex2 { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
Post-Action $ex1 "delivery-confirmed"
Wait-Order $ex1 { param($o) $o.order.status -eq "COMPLETED" } | Out-Null
function Get-Export($query) {
  $r = Invoke-WebRequest -Uri "$BaseUrl/orders/export.csv?$query" -Headers $auth -UseBasicParsing
  $text = [Text.Encoding]::UTF8.GetString($r.RawContentStream.ToArray())
  [pscustomobject]@{ type = $r.Headers["Content-Type"]; file = $r.Headers["Content-Disposition"]; bom = $text[0] -eq [char]0xFEFF; rows = @($text.TrimStart([char]0xFEFF) | ConvertFrom-Csv) }
}
$exAll = Get-Export "q=$exTag"
Check "the export is a UTF-8 CSV download with our two orders, newest first" ($exAll.type -like "text/csv*" -and $exAll.file -like 'attachment; filename="orders-all-*.csv"' -and $exAll.bom -and $exAll.rows.Count -eq 2 -and $exAll.rows[0].order_id -eq $ex2 -and $exAll.rows[1].order_id -eq $ex1)
$exOrder = (Get-Order $ex1).order
$exRow = $exAll.rows[1]
Check "a row has what the order has: status, amount, carrier, tracking number" ($exRow.status -eq "COMPLETED" -and [decimal]$exRow.amount_eur -eq 40 -and $exRow.carrier -and $exRow.carrier -eq $exOrder.shipping.carrier -and $exRow.tracking_number -eq $exOrder.trackingNumber -and $exRow.customer_email -eq "$exTag@example.com" -and $exRow.completed_at)
$exDone = Get-Export "q=$exTag&status=completed"; $exRun = Get-Export "q=$exTag&status=running"
Check "the status groups split them" ($exDone.rows.Count -eq 1 -and $exDone.rows[0].order_id -eq $ex1 -and $exRun.rows.Count -eq 1 -and $exRun.rows[0].order_id -eq $ex2)
$exDay = (Get-Date).ToUniversalTime().AddDays(1).ToString("yyyy-MM-dd"); $exOld = (Get-Date).ToUniversalTime().AddDays(-3).ToString("yyyy-MM-dd")
Check "days limit it" ((Invoke-RestMethod -Uri "$BaseUrl/orders/export/count?q=$exTag&from=$exOld&to=$exDay" -Headers $auth).orders -eq 2 -and (Invoke-RestMethod -Uri "$BaseUrl/orders/export/count?q=$exTag&to=$exOld" -Headers $auth).orders -eq 0)
$exStats = Invoke-RestMethod -Uri "$BaseUrl/orders/stats" -Headers $auth
$exTotal = (Invoke-RestMethod -Uri "$BaseUrl/orders/export/count" -Headers $auth).orders
$exEvery = Get-Export ""
Check "without a filter it has every order, more than the list's 200" ([math]::Abs($exTotal - $exStats.total) -le 1 -and [math]::Abs($exEvery.rows.Count - $exTotal) -le 1) "stats=$($exStats.total) count=$exTotal rows=$($exEvery.rows.Count)"
Check "a wrong filter is refused" ((Get-StatusCode GET "$BaseUrl/orders/export.csv?status=nope") -eq 400 -and (Get-StatusCode GET "$BaseUrl/orders/export.csv?from=2026-12-02&to=2026-12-01") -eq 400 -and (Get-StatusCode GET "$BaseUrl/orders/export.csv?zone=Mars/Base") -eq 400)
Post-Action $ex2 "delivery-confirmed"
$exFinal = Wait-Order $ex2 { param($o) $o.order.status -eq "COMPLETED" }
Check "the test orders complete" ($exFinal.order.status -eq "COMPLETED")

Write-Host "`n48. Try a decision (evaluated without a process, any version)"
function Invoke-Trial($id, $body) { Invoke-RestMethod -Method Post -Uri "$BaseUrl/ops/decisions/$id/try" -Headers $auth -ContentType "application/json" -Body ($body | ConvertTo-Json -Depth 8) }
$trOrder = New-Order @{ customerEmail = "trial-$(Get-Random -Maximum 99999999)@example.com"; amount = 40; items = $item; shippingCountry = "FR"; expressShipping = $true }
$trO = Wait-Order $trOrder { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" }
$trForm = $null; $deadline = (Get-Date).AddSeconds(30)
do { try { $trForm = Invoke-RestMethod -Uri "$BaseUrl/ops/decisions/shipping-carrier/try?orderId=$trOrder" -Headers $auth } catch { Start-Sleep -Seconds 1 } } until ($trForm -or (Get-Date) -gt $deadline)
$trNames = @($trForm.variables | ForEach-Object { $_.name } | Sort-Object)
Check "the carrier graph asks for the variables its decisions read, not for their results" (($trNames -join ",") -eq "expressShipping,items,shippingCountry") "$($trNames -join ',')"
Check "the form starts with the order's own values" ($trForm.example.shippingCountry -eq "FR" -and $trForm.example.expressShipping -eq $true -and @($trForm.example.items).Count -ge 1 -and $trForm.versions[0] -ge $trForm.fromVersion) "$($trForm.example | ConvertTo-Json -Compress -Depth 5)"
$tr = Invoke-Trial "shipping-carrier" @{ variables = $trForm.example; version = $trForm.fromVersion }
$trOut = $tr.runs[0].output | ConvertFrom-Json
Check "the same values on the same version decide what the process decided" ($trOut.carrier -eq $trO.order.shipping.carrier -and [decimal]$trOut.cost -eq [decimal]$trO.order.shipping.cost -and $tr.runs[0].decisions.Count -eq 3 -and $null -eq $tr.same) "trial=$($trOut.carrier)/$($trOut.cost) order=$($trO.order.shipping.carrier)/$($trO.order.shipping.cost)"
$trDe = Invoke-Trial "shipping-carrier" @{ variables = @{ shippingCountry = "DE"; expressShipping = $false; items = @(@{ sku = "X"; quantity = 1 }) } }
$trZone = @($trDe.runs[0].decisions | Where-Object { $_.decisionId -eq "shippingZone" })[0]
Check "other values match other rules, through the required decisions" ($trZone.output -eq '"DOMESTIC"' -and $trZone.rules[0].index -eq 1 -and $trDe.runs[0].version -eq $trForm.versions[0])
$trCmp = Invoke-Trial "shipping-carrier" @{ variables = $trForm.example; version = $trForm.versions[0]; compareWith = $trForm.versions[-1] }
$trA = ($trCmp.runs[0].output | ConvertFrom-Json | ConvertTo-Json -Compress); $trB = ($trCmp.runs[1].output | ConvertFrom-Json | ConvertTo-Json -Compress)
Check "two versions are compared with the same values" ($trCmp.runs.Count -eq 2 -and $trCmp.runs[1].version -eq $trForm.versions[-1] -and $trCmp.same -eq ($trA -eq $trB)) "same=$($trCmp.same) $trA $trB"
$trAp = Invoke-Trial "order-approval" @{ variables = @{ amount = 5000; customerTier = "STANDARD" } }
$trVip = Invoke-Trial "order-approval" @{ variables = @{ amount = 5000; customerTier = "VIP" } }
Check "what if this customer were a VIP: approval needed or not" ($trAp.runs[0].output -eq "true" -and $trVip.runs[0].output -eq "false")
Check "an unknown decision, version or order, and an order that never came to the decision, give 404" ((Get-StatusCode GET "$BaseUrl/ops/decisions/nope/try") -eq 404 -and (Get-StatusCode POST "$BaseUrl/ops/decisions/order-approval/try" '{"variables":{},"version":99999}') -eq 404 -and (Get-StatusCode GET "$BaseUrl/ops/decisions/order-approval/try?orderId=ORD-NOPE") -eq 404 -and (Get-StatusCode GET "$BaseUrl/ops/decisions/supplier-choice/try?orderId=$trOrder") -eq 404)
Post-Action $trOrder "delivery-confirmed"
$trFinal = Wait-Order $trOrder { param($o) $o.order.status -eq "COMPLETED" }
Check "the test order completes" ($trFinal.order.status -eq "COMPLETED")

Write-Host "`n49. Started and finished (throughput per hour or day)"
$tpOrder = New-Order @{ customerEmail = "throughput-$(Get-Random -Maximum 99999999)@example.com"; amount = 40; items = $item }
Wait-Order $tpOrder { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
Post-Action $tpOrder "delivery-confirmed"
$tpDone = Wait-Order $tpOrder { param($o) $o.order.status -eq "COMPLETED" }
Start-Sleep -Seconds 16   # past the 15-second cache, and time for the search data to catch up
function Get-CamundaCount($filter) {
  (Invoke-RestMethod -Method Post -Uri "$CamundaUrl/v2/process-instances/search" -ContentType "application/json" -Body (@{ filter = $filter; page = @{ limit = 1 } } | ConvertTo-Json -Depth 5)).page.totalItems
}
function Get-Stamp($t) { if ($t -is [DateTime]) { $t.ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ss.fffZ") } else { ([DateTimeOffset]::Parse($t)).UtcDateTime.ToString("yyyy-MM-ddTHH:mm:ss.fffZ") } }
$tpDay = Invoke-RestMethod -Uri "$BaseUrl/ops/throughput/order-process?window=DAY" -Headers $auth
$tpWeek = Invoke-RestMethod -Uri "$BaseUrl/ops/throughput/order-process?window=WEEK" -Headers $auth
$tpRun = Get-CamundaCount @{ processDefinitionId = "order-process"; state = "ACTIVE" }
Check "24 hours or 7 days, the last one ending now with what is in progress now" ($tpDay.buckets.Count -eq 24 -and $tpWeek.buckets.Count -eq 7 -and $tpDay.buckets[-1].runningAtEnd -eq $tpDay.runningNow -and [math]::Abs($tpDay.runningNow - $tpRun) -le 1) "app=$($tpDay.runningNow) camunda=$tpRun"
$tpLast = @($tpDay.buckets | Select-Object -Last 2)
Check "our order counts as started and completed in the latest hours" ((($tpLast | Measure-Object started -Sum).Sum -ge 1) -and (($tpLast | Measure-Object completed -Sum).Sum -ge 1))
$tpWrong = @()
foreach ($b in @($tpWeek.buckets | Select-Object -Last 4)) {
  $range = @{ '$gte' = (Get-Stamp $b.from); '$lt' = (Get-Stamp $b.to) }
  $s = Get-CamundaCount @{ processDefinitionId = "order-process"; startDate = $range }
  $c = Get-CamundaCount @{ processDefinitionId = "order-process"; state = "COMPLETED"; endDate = $range }
  $x = Get-CamundaCount @{ processDefinitionId = "order-process"; state = "TERMINATED"; endDate = $range }
  if ([math]::Abs($s - $b.started) -gt 1 -or [math]::Abs($c - $b.completed) -gt 1 -or [math]::Abs($x - $b.cancelled) -gt 1) { $tpWrong += "$($b.from): app $($b.started)/$($b.completed)/$($b.cancelled) camunda $s/$c/$x" }
}
Check "each day has as many started, completed and cancelled as Camunda finds" ($tpWrong.Count -eq 0) ($tpWrong -join "; ")
$tpFlow = $true; $tpPrev = $tpWeek.runningBefore
foreach ($b in $tpWeek.buckets) { $tpPrev = $tpPrev + $b.started - $b.completed - $b.cancelled; if ($tpPrev -ne $b.runningAtEnd) { $tpFlow = $false } }
Check "what is in progress follows from what started and ended" ($tpFlow -and $tpPrev -eq $tpWeek.runningNow)
$tpTokyo = Invoke-RestMethod -Uri "$BaseUrl/ops/throughput/order-process?window=WEEK&zone=Asia/Tokyo" -Headers $auth
Check "days start at midnight in the caller's time zone" ((Get-Stamp $tpWeek.buckets[2].from) -like "*T00:00:00.000Z" -and (Get-Stamp $tpTokyo.buckets[2].from) -like "*T15:00:00.000Z")
Check "an unknown process, window or time zone is refused" ((Get-StatusCode GET "$BaseUrl/ops/throughput/nope") -eq 404 -and (Get-StatusCode GET "$BaseUrl/ops/throughput/order-process?window=YEAR") -eq 400 -and (Get-StatusCode GET "$BaseUrl/ops/throughput/order-process?zone=Mars/Base") -eq 400)

Write-Host "`n50. One customer across orders, returns and messages"
$cuName = "customer-$(Get-Random -Maximum 99999999)"
$cuEmail = "$cuName@example.com"
$cuDone = New-Order @{ customerEmail = $cuEmail; amount = 40; items = $item }
$cuRun = New-Order @{ customerEmail = $cuEmail.ToUpper().Replace("EXAMPLE.COM", "example.com"); customerTier = "VIP"; amount = 60; items = $item }
foreach ($id in $cuDone, $cuRun) { Wait-Order $id { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null }
Post-Action $cuDone "delivery-confirmed"
Wait-Order $cuDone { param($o) $o.order.status -eq "COMPLETED" } | Out-Null
function Get-Customer($address) { Invoke-RestMethod -Uri "$BaseUrl/customers/one?email=$([uri]::EscapeDataString($address))" -Headers $auth }
$cu = Get-Customer $cuEmail
Check "two orders, one address in two spellings: one customer" ($cu.email -eq $cuEmail -and $cu.totals.orders -eq 2 -and $cu.totals.completed -eq 1 -and $cu.totals.running -eq 1 -and $cu.tier -eq "VIP")
$cuPaid = (Get-Order $cuDone).order
$cuPaid = if ($null -ne $cuPaid.total) { $cuPaid.total } else { $cuPaid.amount }
Check "spent is what the completed order paid ($cuPaid)" ([double]$cu.totals.spent -eq [double]$cuPaid)
Check "the running order says where it is in Camunda: $($cu.running[0].steps -join ', ')" (@($cu.running).Count -eq 1 -and $cu.running[0].orderId -eq $cuRun -and @($cu.running[0].steps).Count -ge 1 -and -not $cu.running[0].incident)
$cuFound = @(Invoke-RestMethod -Uri "$BaseUrl/customers?q=$($cuName.ToUpper())" -Headers $auth)
Check "found by part of the address" ($cuFound.Count -eq 1 -and $cuFound[0].email -eq $cuEmail -and $cuFound[0].orders -eq 2 -and $cuFound[0].running -eq 1)
$cuReturn = (Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders/$cuDone/returns" -Headers $auth -ContentType "application/json" -Body '{"reason":"DAMAGED"}').returnId
$cu = Get-Customer $cuEmail
Check "a new return is open" (@($cu.open | Where-Object { $_.type -eq "RETURN" -and $_.id -eq $cuReturn -and $_.orderId -eq $cuDone }).Count -eq 1)
$cuDeadline = (Get-Date).AddSeconds(60)
do { Start-Sleep -Milliseconds 1000; $cuCode = Get-StatusCode POST "$BaseUrl/returns/$cuReturn/item-received" } while ($cuCode -ge 400 -and (Get-Date) -lt $cuDeadline)
do { Start-Sleep -Milliseconds 1000; $cuCode = Get-StatusCode POST "$BaseUrl/returns/$cuReturn/inspection" '{"accepted":true,"condition":"DAMAGED"}' } while ($cuCode -ge 400 -and (Get-Date) -lt $cuDeadline)
Post-Action $cuRun "delivery-confirmed"
Wait-Order $cuRun { param($o) $o.order.status -eq "COMPLETED" } | Out-Null
do { Start-Sleep -Milliseconds 1000; $cu = Get-Customer $cuEmail } while (@($cu.open).Count -gt 0 -and (Get-Date) -lt $cuDeadline)
Check "accepted: refunded, and nothing is open or in progress any more" ([double]$cu.totals.refunded -gt 0 -and @($cu.open).Count -eq 0 -and @($cu.running).Count -eq 0)
$cuTimes = @($cu.history | ForEach-Object { if ($_.at -is [DateTime]) { $_.at.ToUniversalTime() } else { [DateTimeOffset]::Parse($_.at).UtcDateTime } })
$cuSorted = $true; for ($i = 1; $i -lt $cuTimes.Count; $i++) { if ($cuTimes[$i] -gt $cuTimes[$i - 1]) { $cuSorted = $false } }
$cuTypes = @($cu.history | ForEach-Object { "$($_.type)/$($_.what)" })
Check "the history has the orders, the return and the messages, newest first" ($cuSorted -and $cuTypes -contains "ORDER/PLACED" -and $cuTypes -contains "ORDER/COMPLETED" -and $cuTypes -contains "RETURN/REFUNDED" -and @($cu.history | Where-Object { $_.type -eq "MESSAGE" }).Count -ge 2)
Check "an unknown address is 404, none or an oversized limit 400" ((Get-StatusCode GET "$BaseUrl/customers/one?email=nobody-$cuName@example.com") -eq 404 -and (Get-StatusCode GET "$BaseUrl/customers/one?email=") -eq 400 -and (Get-StatusCode GET "$BaseUrl/customers?limit=500") -eq 400)

Write-Host "`n51. Deployed resources (files in Camunda against this app's)"
$drAll = Invoke-RestMethod -Uri "$BaseUrl/ops/resources" -Headers $auth
$drProcesses = @($drAll.resources | Where-Object { $_.type -eq "PROCESS" })
$drModels = @($drAll.resources | Where-Object { $_.type -eq "DECISION" })
function Get-Deployed($type, $id) { $drAll.resources | Where-Object { $_.type -eq $type -and $_.id -eq $id } }
function Get-CamundaTotal($what) { (Invoke-RestMethod -Method Post -Uri "$CamundaUrl/v2/$what/search" -ContentType "application/json" -Body '{"page":{"limit":1}}').page.totalItems }
function Get-Text($uri, $headers) {
  $r = Invoke-WebRequest -UseBasicParsing -Uri $uri -Headers $headers
  $script:drHeader = "$($r.Headers['Content-Disposition'])"
  $r.RawContentStream.Position = 0
  (New-Object System.IO.StreamReader($r.RawContentStream, [Text.Encoding]::UTF8)).ReadToEnd().Replace("`r", "").Trim()
}
$drVersions = ($drProcesses | ForEach-Object { @($_.versions).Count } | Measure-Object -Sum).Sum
$drModelVersions = ($drModels | ForEach-Object { @($_.versions).Count } | Measure-Object -Sum).Sum
Check "every process and decision version Camunda has is listed ($drVersions + $drModelVersions)" ($drVersions -eq (Get-CamundaTotal "process-definitions") -and $drModelVersions -eq (Get-CamundaTotal "decision-requirements"))
$drOrder = Get-Deployed "PROCESS" "order-process"
Check "the newest order-process (version $($drOrder.versions[0].version)) is this app's file" ($drOrder.match -eq "SAME" -and $drOrder.appFile -eq "order-process.bpmn" -and $drOrder.appVersion -eq $drOrder.versions[0].version)
$drFile = [IO.File]::ReadAllText((Join-Path $PSScriptRoot "..\src\main\resources\camunda\order-process.bpmn"), [Text.Encoding]::UTF8).Replace("`r", "").Trim()
$drGot = Get-Text "$BaseUrl/ops/resources/PROCESS/$($drOrder.versions[0].key)" $auth
Check "downloaded, it is the file in the project" ($drGot -ceq $drFile -and $drHeader -like "attachment*order-process-v$($drOrder.versions[0].version).bpmn*") $drHeader
$drOld = @($drOrder.versions)[-1]
Check "an old version ($($drOld.version)) is what Camunda has for it" ((Get-Text "$BaseUrl/ops/resources/PROCESS/$($drOld.key)" $auth) -ceq (Get-Text "$CamundaUrl/v2/process-definitions/$($drOld.key)/xml" @{}))
Check "the order process uses the shipping process and the approval form, and they say so" (@($drOrder.uses | Where-Object { $_.type -eq "PROCESS" -and $_.id -eq "shipping-process" }).Count -eq 1 -and (Get-Deployed "PROCESS" "shipping-process").usedBy -contains "order-process" -and (Get-Deployed "FORM" "approve-order").usedBy -contains "order-process")
$drCarrier = Get-Deployed "DECISION" "Definitions_ShippingCarrier"
Check "a decision model lists its decisions and who uses them" (@($drCarrier.decisions).Count -ge 1 -and @($drCarrier.usedBy).Count -ge 1) "$($drCarrier.decisions) used by $($drCarrier.usedBy)"
$drForm = Get-Deployed "FORM" "approve-order"
$drFormFile = if (@($drForm.versions).Count) { Get-Text "$BaseUrl/ops/resources/FORM/$($drForm.versions[0].key)" $auth | ConvertFrom-Json }
Check "the approval form, found through the tasks that use it, can be downloaded" ($drFormFile.id -eq "approve-order" -and @($drFormFile.components).Count -gt 0)
Check "an unknown key is 404, an unknown type 400" ((Get-StatusCode GET "$BaseUrl/ops/resources/PROCESS/1") -eq 404 -and (Get-StatusCode GET "$BaseUrl/ops/resources/DECISION/1") -eq 404 -and (Get-StatusCode GET "$BaseUrl/ops/resources/FORM/1") -eq 404 -and (Get-StatusCode GET "$BaseUrl/ops/resources/SCRIPT/1") -eq 400)

Write-Host "`n52. Quick search (one box for every id, number and address)"
$qsMail = "quick-$(Get-Random -Maximum 99999999)@example.com"
$qsOrder = New-Order @{ customerEmail = $qsMail; amount = 40; items = $item }
$qs = Wait-Order $qsOrder { param($o) $o.order.trackingNumber -and (Has-Step $o "ReceiveTask_AwaitDelivery") }
function Find-Quick($text) { @(Invoke-RestMethod -Uri "$BaseUrl/search?q=$([uri]::EscapeDataString($text))" -Headers $auth | ForEach-Object { $_ }) }
$h = @(Find-Quick $qsOrder.ToLower())
Check "an order by its id, in any case, first" ($h[0].type -eq "ORDER" -and $h[0].id -eq $qsOrder -and $h[0].status -eq $qs.order.status)
$h = @(Find-Quick $qs.order.trackingNumber)
Check "an order by its tracking number, saying what matched" (@($h | Where-Object { $_.id -eq $qsOrder -and $_.why -eq "tracking number: $($qs.order.trackingNumber)" }).Count -eq 1)
$h = @(Find-Quick $qsMail.Substring(0, 12))
Check "a customer by part of the address" (@($h | Where-Object { $_.type -eq "CUSTOMER" -and $qsMail.StartsWith($_.id.Substring(0, 12)) }).Count -ge 1)
$h = @(Find-Quick "$($qs.order.processInstanceKey)")
Check "an order by its process instance key" ($h.Count -eq 1 -and $h[0].id -eq $qsOrder)
$qsChild = @((Invoke-RestMethod -Method Post -Uri "$CamundaUrl/v2/process-instances/search" -ContentType "application/json" -Body (@{ filter = @{ parentProcessInstanceKey = "$($qs.order.processInstanceKey)" } } | ConvertTo-Json)).items)[0]
$h = @(Find-Quick "$($qsChild.processInstanceKey)")
Check "and by the key of the shipping instance it called" ($h.Count -eq 1 -and $h[0].id -eq $qsOrder -and $h[0].why -like "*shipping-process*")
Check "products too; nothing for an unknown text; one character is refused" (@(Find-Quick "SKU-1" | Where-Object { $_.type -eq "PRODUCT" -and $_.id -eq "SKU-1" }).Count -eq 1 -and @(Find-Quick "no-such-thing-%").Count -eq 0 -and (Get-StatusCode GET "$BaseUrl/search?q=a") -eq 400)
Post-Action $qsOrder "delivery-confirmed"

Write-Host "`n53. Team notes on an order"
$noOrder = New-Order @{ customerEmail = "notes-$(Get-Random -Maximum 99999999)@example.com"; amount = 40; items = $item }
Wait-Order $noOrder { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
function Add-Note($orderId, $text, $author) { Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders/$orderId/notes" -Headers $auth -ContentType "application/json; charset=utf-8" -Body ([Text.Encoding]::UTF8.GetBytes((@{ text = $text; author = $author } | ConvertTo-Json))) }
function Get-Notes($orderId) { @(Invoke-RestMethod -Uri "$BaseUrl/orders/$orderId/notes" -Headers $auth | ForEach-Object { $_ }) }
$n1 = Add-Note $noOrder "Customer called: leave it with the neighbour" "Anna"
$n2 = Add-Note $noOrder "<b>Second</b> note" $null
$no = @(Get-Notes $noOrder)
Check "two notes, newest first, with who wrote them" ($no.Count -eq 2 -and $no[0].noteId -eq $n2.noteId -and $no[0].author -and $no[1].author -eq "Anna" -and $no[1].text -like "Customer called*")
$noCount = Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders/notes/count" -Headers $auth -ContentType "application/json" -Body (@{ orderIds = @($noOrder, "ORD-NOPE") } | ConvertTo-Json)
Check "counted for the order list, only where there are any" ($noCount.$noOrder -eq 2 -and @($noCount.PSObject.Properties).Count -eq 1)
Post-Action $noOrder "delivery-confirmed"
Wait-Order $noOrder { param($o) $o.order.status -eq "COMPLETED" } | Out-Null
Add-Note $noOrder "Written after the process ended" "Anna" | Out-Null
$noVars = Invoke-RestMethod -Method Post -Uri "$CamundaUrl/v2/variables/search" -ContentType "application/json" -Body (@{ filter = @{ processInstanceKey = "$((Get-Order $noOrder).order.processInstanceKey)" } } | ConvertTo-Json)
Check "a finished order still takes notes; Camunda never sees them" (@(Get-Notes $noOrder).Count -eq 3 -and @($noVars.items | Where-Object { "$($_.value)" -like "*neighbour*" }).Count -eq 0)
Check "deleted once; through another order or twice: 404" ((Get-StatusCode DELETE "$BaseUrl/orders/ORD-NOPE/notes/$($n1.noteId)") -eq 404 -and (Get-StatusCode DELETE "$BaseUrl/orders/$noOrder/notes/$($n1.noteId)") -eq 204 -and (Get-StatusCode DELETE "$BaseUrl/orders/$noOrder/notes/$($n1.noteId)") -eq 404)
Check "an empty or too long note is 400, an unknown order 404" ((Get-StatusCode POST "$BaseUrl/orders/$noOrder/notes" '{"text":" "}') -eq 400 -and (Get-StatusCode POST "$BaseUrl/orders/$noOrder/notes" (@{ text = "x" * 1001 } | ConvertTo-Json)) -eq 400 -and (Get-StatusCode POST "$BaseUrl/orders/ORD-NOPE/notes" '{"text":"x"}') -eq 404)

Write-Host "`n54. Receipt of a paid order"
$rcOrder = New-Order @{ customerEmail = "receipt-$(Get-Random -Maximum 99999999)@example.com"; customerTier = "VIP"; amount = 100; items = @(@{ sku = "SKU-1"; quantity = 2 }) }
Wait-Order $rcOrder { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
$rc = Invoke-RestMethod -Uri "$BaseUrl/orders/$rcOrder/receipt" -Headers $auth
$rcO = (Get-Order $rcOrder).order
$rcTotal = if ($null -ne $rcO.total) { [double]$rcO.total } else { [double]$rcO.amount }
Check "total, discount and payment are the order's ($rcTotal EUR)" ([double]$rc.total -eq $rcTotal -and [double]$rc.amount - [double]$rc.discount -eq $rcTotal -and [double]$rc.byCard + [double]$rc.byGiftCard -eq $rcTotal -and $rc.payment -eq $rcO.transactionId)
Check "items with their names, nothing refunded" (@($rc.lines).Count -eq 1 -and $rc.lines[0].quantity -eq 2 -and $rc.lines[0].name -ne "SKU-1" -and @($rc.refunds).Count -eq 0 -and [double]$rc.kept -eq $rcTotal)
$rcPage = Invoke-WebRequest -UseBasicParsing -Uri "$BaseUrl/orders/$rcOrder/receipt.html?zone=Asia/Tokyo" -Headers $auth
Check "the page is HTML with the same numbers; its style is there" ("$($rcPage.Headers['Content-Type'])" -like "text/html*" -and $rcPage.Content -like "*Receipt $rcOrder*" -and $rcPage.Content.Contains($rcO.transactionId) -and (Get-StatusCode GET "$BaseUrl/receipt.css") -eq 200)
Post-Action $rcOrder "delivery-confirmed"
$rcBad = New-Order @{ customerEmail = "receipt-$(Get-Random -Maximum 99999999)@example.com"; amount = 100; paymentMethod = "DECLINED-CARD"; items = $item }
$rcO = Wait-Order $rcBad { param($o) $o.order.status -eq "PAYMENT_FAILED" }
Check "an order that wasn't paid has none (409); unknown order 404, unknown time zone 400" ($rcO.order.status -eq "PAYMENT_FAILED" -and (Get-StatusCode GET "$BaseUrl/orders/$rcBad/receipt") -eq 409 -and (Get-StatusCode GET "$BaseUrl/orders/ORD-NOPE/receipt.html") -eq 404 -and (Get-StatusCode GET "$BaseUrl/orders/$rcOrder/receipt.html?zone=Mars") -eq 400)

Write-Host "`n55. Product demand (sold, missed, returned, how long the stock lasts)"
$pdSku = "E2E-PD-$(Get-Random -Maximum 99999999)"
Invoke-RestMethod -Method Put -Uri "$BaseUrl/inventory/$pdSku" -Headers $auth -ContentType "application/json" -Body (@{ name = "E2E product (demand)"; stock = 100; reorderLevel = 0; reorderQuantity = 0 } | ConvertTo-Json) | Out-Null
$pdOrder = New-Order @{ customerEmail = "demand-$(Get-Random -Maximum 99999999)@example.com"; amount = 40; items = @(@{ sku = $pdSku; quantity = 60 }) }
Wait-Order $pdOrder { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
$pdMiss = New-Order @{ customerEmail = "demand-$(Get-Random -Maximum 99999999)@example.com"; amount = 40; items = @(@{ sku = $pdSku; quantity = 70 }) }
Wait-Order $pdMiss { param($o) $o.order.status -eq "CANCELLED_NO_STOCK" } | Out-Null
function Get-Demand($query) { Invoke-RestMethod -Uri "$BaseUrl/inventory/demand?$query" -Headers $auth }
$pd = Get-Demand "days=1&limit=200"
$pdRow = @($pd.products | Where-Object { $_.sku -eq $pdSku })[0]
Check "60 sold and 70 missed for lack of stock, in two orders" ($pdRow.sold -eq 60 -and $pdRow.missed -eq 70 -and $pdRow.orders -eq 2 -and $pdRow.stock -eq 40) "sold $($pdRow.sold) missed $($pdRow.missed) stock $($pdRow.stock)"
Check "the 40 left last 40/60 of a day" ($pdRow.perDay -eq 60 -and $pdRow.daysLeft -eq 0.7)
$pdAsked = @($pd.products | ForEach-Object { $_.sold + $_.open + $_.missed })
$pdSorted = $true; for ($i = 1; $i -lt $pdAsked.Count; $i++) { if ($pdAsked[$i] -gt $pdAsked[$i - 1]) { $pdSorted = $false } }
Check "most asked for first; a longer window never counts less" ($pdSorted -and (Get-Demand "days=30&limit=1").sold -ge $pd.sold -and @((Get-Demand "days=30&limit=1").products).Count -eq 1)
Check "days or limit out of range: 400" ((Get-StatusCode GET "$BaseUrl/inventory/demand?days=0") -eq 400 -and (Get-StatusCode GET "$BaseUrl/inventory/demand?limit=201") -eq 400)
Post-Action $pdOrder "delivery-confirmed"

Write-Host "`n56. Process handbook (a process in words)"
$hb = Invoke-RestMethod -Uri "$BaseUrl/ops/handbook/order-process" -Headers $auth
$hbIds = @($hb.steps | ForEach-Object { $_.id })
Check "the order process in the order of the flow (version $($hb.version), $($hbIds.Count) steps)" ($hbIds[0] -eq "StartEvent_OrderReceived" -and [array]::IndexOf($hbIds, "Task_ReserveStock") -gt 0 -and [array]::IndexOf($hbIds, "Task_ReserveStock") -lt [array]::IndexOf($hbIds, "Task_ChargeCard") -and [array]::IndexOf($hbIds, "Task_ChargeCard") -lt [array]::IndexOf($hbIds, "CallActivity_ShipAndDeliver"))
$hbCharge = @($hb.steps | Where-Object { $_.id -eq "Task_ChargeCard" })[0]
Check "a step says its job, the error that can happen and how it is undone" ($hbCharge.text -like "*charge-card*" -and @($hbCharge.events | Where-Object { $_ -like "*CARD_DECLINED*" }).Count -eq 1 -and @($hbCharge.events | Where-Object { $_ -like "Undone by*refund-payment*" }).Count -eq 1)
$hbFile = Invoke-WebRequest -UseBasicParsing -Uri "$BaseUrl/ops/handbook.md" -Headers $auth
$hbText = if ($hbFile.Content -is [byte[]]) { [Text.Encoding]::UTF8.GetString($hbFile.Content) } else { $hbFile.Content }
$hbMissing = @("order-process", "shipping-process", "restock-process", "return-process", "recall-process", "subscription-process", "stock-report", "support-case" | Where-Object { -not $hbText.Contains("``$_``, version ") })
Check "one Markdown file with all eight processes" ("$($hbFile.Headers['Content-Disposition'])" -like "*process-handbook.md*" -and $hbMissing.Count -eq 0) "missing: $hbMissing"
Check "one process as a file; unknown process: 404" ((Get-StatusCode GET "$BaseUrl/ops/handbook/support-case.md") -eq 200 -and (Get-StatusCode GET "$BaseUrl/ops/handbook/nope") -eq 404 -and (Get-StatusCode GET "$BaseUrl/ops/handbook/nope.md") -eq 404)

Write-Host "`n57. Approvals report"
function Get-Approvals($days) { Invoke-RestMethod -Uri "$BaseUrl/ops/approvals?days=$days" -Headers $auth }
function Decide-Order($orderId, $approved, $approver) {
  $deadline = (Get-Date).AddSeconds(30)
  do { # 409 until the task search has the task
    try {
      Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders/$orderId/approval" -Headers $auth -ContentType "application/json" `
        -Body (@{ approved = $approved; approver = $approver } | ConvertTo-Json) | Out-Null
      return
    } catch { Start-Sleep -Seconds 1 }
  } until ((Get-Date) -gt $deadline)
}
$arWho = "E2E-$(Get-Random -Maximum 99999999)"
$arYes = New-Order @{ customerEmail = "report-$(Get-Random -Maximum 99999999)@example.com"; amount = 1500; items = $item }
$arNo = New-Order @{ customerEmail = "report-$(Get-Random -Maximum 99999999)@example.com"; amount = 1600; items = $item }
Decide-Order $arYes $true $arWho
Decide-Order $arNo $false $arWho.ToLower()
$arDeadline = (Get-Date).AddSeconds(40)
do {
  Start-Sleep -Seconds 2
  $ar = Get-Approvals 1
  $arMine = @($ar.approvers | Where-Object { $_.approver -eq $arWho })[0]
} until (($arMine.decided -eq 2 -and $arMine.approved + $arMine.rejected -eq 2) -or (Get-Date) -gt $arDeadline)
Check "one approver (whatever the case): one yes, one no, 1500 EUR approved" ($arMine.decided -eq 2 -and $arMine.approved -eq 1 -and $arMine.rejected -eq 1 -and [double]$arMine.approvedAmount -eq 1500) "$($arMine | ConvertTo-Json -Compress)"
$arD = @($ar.latest | Where-Object { $_.orderId -eq $arNo })[0]
Check "the rejection is among the latest, in time, with how long it took" ($arD.approved -eq $false -and $arD.tookMs -gt 0 -and -not $arD.late -and $arD.round -eq 1)
Check "totals add up; a longer window never has fewer" ($ar.approved + $ar.rejected -le $ar.decided -and (Get-Approvals 30).decided -ge $ar.decided -and $ar.medianMs -le $ar.p90Ms)
Check "days out of range: 400" ((Get-StatusCode GET "$BaseUrl/ops/approvals?days=0") -eq 400 -and (Get-StatusCode GET "$BaseUrl/ops/approvals?days=91") -eq 400)
Wait-Order $arYes { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
Post-Action $arYes "delivery-confirmed"

Write-Host "`n58. Alerts"
function Set-Rule($rule, $limit, $enabled) {
  Invoke-RestMethod -Method Put -Uri "$BaseUrl/ops/alerts/rules/$rule" -Headers $auth -ContentType "application/json" -Body (@{ limit = $limit; enabled = $enabled } | ConvertTo-Json)
}
function Test-Alerts { Invoke-RestMethod -Method Post -Uri "$BaseUrl/ops/alerts/check" -Headers $auth }
function Set-AlertProduct($stock) {
  Invoke-RestMethod -Method Put -Uri "$BaseUrl/inventory/$alSku" -Headers $auth -ContentType "application/json" -Body (@{ name = "E2E product (alerts)"; stock = $stock; reorderLevel = 5; reorderQuantity = 10 } | ConvertTo-Json) | Out-Null
}
$alSku = "E2E-AL-$(Get-Random -Maximum 99999999)"
Set-AlertProduct 50
$al = Test-Alerts
$alRule = @($al.rules | Where-Object { $_.rule -eq "PRODUCTS_LOW" })[0]
Check "six rules, all values read, Camunda answers" (@($al.rules).Count -eq 6 -and @($al.rules | Where-Object { $_.enabled -and $null -eq $_.value }).Count -eq 0 -and @($al.rules | Where-Object { $_.rule -eq "CAMUNDA_UNREACHABLE" })[0].value -eq 0)
try {
  $alBase = if ($null -ne $alRule.value) { $alRule.value } else { @((Set-Rule "PRODUCTS_LOW" 1000000 $true).rules | Where-Object { $_.rule -eq "PRODUCTS_LOW" })[0].value }
  $al = Set-Rule "PRODUCTS_LOW" $alBase $true
  $alQuiet = @($al.active | Where-Object { $_.rule -eq "PRODUCTS_LOW" }).Count -eq 0
  Set-AlertProduct 3
  $al = Test-Alerts
  $alOne = @($al.active | Where-Object { $_.rule -eq "PRODUCTS_LOW" })[0]
  Check "at the limit quiet, one product more raises an alert" ($alQuiet -and $alOne.value -eq $alBase + 1 -and $alOne.limit -eq $alBase) "base $alBase value $($alOne.value)"
  $alNew = (Invoke-RestMethod -Uri "$BaseUrl/ops/alerts/unseen" -Headers $auth).count
  $alSeen = Invoke-RestMethod -Method Post -Uri "$BaseUrl/ops/alerts/$($alOne.alertId)/seen" -Headers $auth
  Check "seen: still active, one fewer is new" ($alSeen.seenBy -eq "api" -and (Invoke-RestMethod -Uri "$BaseUrl/ops/alerts/unseen" -Headers $auth).count -eq $alNew - 1 -and @((Invoke-RestMethod -Uri "$BaseUrl/ops/alerts" -Headers $auth).active | Where-Object { $_.alertId -eq $alOne.alertId }).Count -eq 1)
  Set-AlertProduct 50
  $al = Test-Alerts
  Check "back within the limit: it ended, with its highest value" (@($al.active | Where-Object { $_.rule -eq "PRODUCTS_LOW" }).Count -eq 0 -and @($al.ended | Where-Object { $_.alertId -eq $alOne.alertId })[0].peak -eq $alBase + 1)
} finally {
  Set-Rule "PRODUCTS_LOW" $alRule.limit $alRule.enabled | Out-Null
}
Check "unknown rule or negative limit: 400; unknown alert: 404" ((Get-StatusCode PUT "$BaseUrl/ops/alerts/rules/NOPE" '{"limit": 1, "enabled": true}') -eq 400 -and (Get-StatusCode PUT "$BaseUrl/ops/alerts/rules/PRODUCTS_LOW" '{"limit": -1, "enabled": true}') -eq 400 -and (Get-StatusCode POST "$BaseUrl/ops/alerts/ALERT-NOPE/seen") -eq 404)

Write-Host "`n59. Compare two orders"
$cmShort = New-Order @{ customerEmail = "compare-$(Get-Random -Maximum 99999999)@example.com"; customerTier = "VIP"; amount = 60; items = $item }
$cmFail = New-Order @{ customerEmail = "compare-$(Get-Random -Maximum 99999999)@example.com"; amount = 60; paymentMethod = "DECLINED-CARD"; items = $item }
Wait-Order $cmShort { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
Wait-Order $cmFail { param($o) $o.order.status -eq "PAYMENT_FAILED" } | Out-Null
$cmDeadline = (Get-Date).AddSeconds(30)
do { # the history lags a moment behind the engine
  Start-Sleep -Seconds 1
  try { $cm = Invoke-RestMethod -Uri "$BaseUrl/orders/$cmShort/compare/$cmFail" -Headers $auth } catch { $cm = $null }
  $cmEnd = @($cm.rows | Where-Object { $_.elementId -eq "End_PaymentFailed" -and $_.right })
  $cmWait = @($cm.rows | Where-Object { $_.elementId -eq "ReceiveTask_AwaitDelivery" -and $_.left })
} until (($cmEnd.Count -eq 1 -and $cmWait.Count -eq 1) -or (Get-Date) -gt $cmDeadline)
$cmRow = @{}; foreach ($r in $cm.rows) { $cmRow["$($r.elementId)#$($r.times)"] = $r }
Check "both registered and charged; only one waits for delivery, only the other ended unpaid" ($cmRow["Task_RegisterOrder#1"].left -and $cmRow["Task_RegisterOrder#1"].right -and $cmRow["Task_ChargeCard#1"].left -and $cmRow["Task_ChargeCard#1"].right -and -not $cmRow["ReceiveTask_AwaitDelivery#1"].right -and -not $cmRow["End_PaymentFailed#1"].left)
Check "says where they part and what differs in the orders" ($cm.splitAt -and $cm.onlyLeft -gt 0 -and $cm.onlyRight -gt 0 -and @($cm.differences | Where-Object { $_.what -eq "Customer tier" -and $_.left -eq "VIP" }).Count -eq 1 -and @($cm.differences | Where-Object { $_.what -eq "Status" }).Count -eq 1) "split at $($cm.splitAt)"
Check "one still runs, the other ended" ($cm.left.running -and -not $cm.right.running)
Check "the same order twice: 409; unknown order: 404" ((Get-StatusCode GET "$BaseUrl/orders/$cmShort/compare/$cmShort") -eq 409 -and (Get-StatusCode GET "$BaseUrl/orders/$cmShort/compare/ORD-NOPE") -eq 404)
Post-Action $cmShort "delivery-confirmed"

Write-Host "`n60. Delivery forecast"
function Get-Forecast($id) { Invoke-RestMethod -Uri "$BaseUrl/orders/$id/forecast" -Headers $auth }
# Five orders delivered moments after they shipped, so there is something to compare with
$fcPast = @(1..5 | ForEach-Object { New-Order @{ customerEmail = "forecast-$(Get-Random -Maximum 99999999)@example.com"; customerTier = "VIP"; amount = 20; items = $item } })
foreach ($id in $fcPast) { Wait-Order $id { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null }
$fcOrder = New-Order @{ customerEmail = "forecast-$(Get-Random -Maximum 99999999)@example.com"; customerTier = "VIP"; amount = 20; items = $item }
Start-Sleep -Seconds 3
foreach ($id in $fcPast) { Post-Action $id "delivery-confirmed" }
foreach ($id in $fcPast) { Wait-Order $id { param($o) $o.order.status -eq "COMPLETED" } | Out-Null }
Wait-Order $fcOrder { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
$fcDeadline = (Get-Date).AddSeconds(20)
do { Start-Sleep -Milliseconds 500; $fc = Get-Forecast $fcOrder } until ($fc.elementId -eq "ReceiveTask_AwaitDelivery" -or (Get-Date) -gt $fcDeadline)
Check "a shipped order is compared with those that waited for delivery before it" ($fc.elementId -eq "ReceiveTask_AwaitDelivery" -and ($fc.available -or $fc.message))
Check "delivered are some of those, likely before late, neither in the past" ((-not $fc.available) -or ($fc.delivered -le $fc.basedOn -and $fc.basedOn -ge 5 -and ((-not $fc.likelyAt) -or ([datetime]$fc.likelyAt -le [datetime]$fc.lateAt -and [datetime]$fc.likelyAt -ge [datetime]$fc.since)))) "$($fc | ConvertTo-Json -Compress)"
$fcDone = Get-Forecast $fcPast[0]
Check "a delivered order has none" (-not $fcDone.available -and $fcDone.message -like "*ended*" -and -not $fcDone.likelyAt)
Check "unknown order: 404" ((Get-StatusCode GET "$BaseUrl/orders/ORD-NOPE/forecast") -eq 404)
Post-Action $fcOrder "delivery-confirmed"

Write-Host "`n61. Stock history"
$smSku = "E2E-SM-$(Get-Random -Maximum 99999999)"
function Set-HistoryProduct($stock) {
  Invoke-RestMethod -Method Put -Uri "$BaseUrl/inventory/$smSku" -Headers $auth -ContentType "application/json" -Body (@{ name = "E2E product (history)"; stock = $stock; reorderLevel = 0; reorderQuantity = 0 } | ConvertTo-Json) | Out-Null
}
Set-HistoryProduct 20
Set-HistoryProduct 20
$smKept = New-Order @{ customerEmail = "history-$(Get-Random -Maximum 99999999)@example.com"; customerTier = "VIP"; amount = 30; items = @(@{ sku = $smSku; quantity = 3 }) }
Wait-Order $smKept { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
$smBack = New-Order @{ customerEmail = "history-$(Get-Random -Maximum 99999999)@example.com"; amount = 30; paymentMethod = "DECLINED-CARD"; items = @(@{ sku = $smSku; quantity = 5 }) }
Wait-Order $smBack { param($o) $o.order.status -eq "PAYMENT_FAILED" } | Out-Null
Set-HistoryProduct 10
$sm = Invoke-RestMethod -Uri "$BaseUrl/inventory/$smSku/movements" -Headers $auth
$smSeen = @($sm.movements | ForEach-Object { "$($_.kind) $($_.change) $($_.stockAfter)" }) -join ", "
Check "every change, the last first; saving the same stock is none" ($smSeen -eq "CORRECTED -7 10, RELEASED 5 17, RESERVED -5 12, RESERVED -3 17, CREATED 20 20") $smSeen
Check "with the order or the person behind it" ($sm.movements[0].reference -eq "api" -and $sm.movements[1].reference -eq $smBack -and $sm.movements[3].reference -eq $smKept)
$smChain = $true; for ($i = 1; $i -lt $sm.movements.Count; $i++) { if ($sm.movements[$i].stockAfter -ne $sm.movements[$i - 1].stockBefore) { $smChain = $false } }
Check "each starts where the one before ended, the last one is the stock" ($smChain -and $sm.movements[0].stockAfter -eq $sm.stock -and $sm.total -eq 5 -and @((Invoke-RestMethod -Uri "$BaseUrl/inventory/$smSku/movements?limit=2" -Headers $auth).movements).Count -eq 2)
Check "unknown product: 404; limit out of range: 400" ((Get-StatusCode GET "$BaseUrl/inventory/E2E-NOPE/movements") -eq 404 -and (Get-StatusCode GET "$BaseUrl/inventory/$smSku/movements?limit=0") -eq 400)
Post-Action $smKept "delivery-confirmed"

Write-Host "`n62. Order again"
$agRun = Get-Random -Maximum 99999999
$agBody = @{ customerEmail = "again-$agRun@example.com"; customerTier = "VIP"; amount = 60; items = @(@{ sku = "SKU-1"; quantity = 2 }, @{ sku = "AGAIN-NOPE-$agRun"; quantity = 1 }); shippingAddress = "Again Street 1, Wien"; shippingCountry = "AT"; expressShipping = $true }
$agOld = New-Order $agBody
Wait-Order $agOld { param($o) @($o.reservations).Count -eq 2 -and $o.order.status -notin @("RECEIVED") } | Out-Null
$ag = Invoke-RestMethod -Uri "$BaseUrl/orders/$agOld/again" -Headers $auth
Check "copies customer, delivery and amount; leaves out a product that doesn't exist and says so" ($ag.customerEmail -eq $agBody.customerEmail -and $ag.customerTier -eq "VIP" -and [double]$ag.amount -eq 60 -and $ag.shippingCountry -eq "AT" -and $ag.expressShipping -and @($ag.items).Count -eq 1 -and $ag.items[0].sku -eq "SKU-1" -and $ag.items[0].quantity -eq 2 -and "$($ag.notes)" -like "*AGAIN-NOPE-$agRun is not a product*")
$agNew = New-Order @{ customerEmail = $ag.customerEmail; customerTier = $ag.customerTier; amount = $ag.amount; items = @($ag.items); shippingCountry = $ag.shippingCountry; expressShipping = $ag.expressShipping }
Wait-Order $agNew { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
$agO = Get-Order $agNew
Check "the copy can be placed as it is, as an order of its own" ($agNew -ne $agOld -and $agO.order.shipping.country -eq "AT" -and $agO.order.trackingNumber)
Post-Action $agNew "delivery-confirmed"
Check "an unknown order is 404; asking places nothing" ((Get-StatusCode GET "$BaseUrl/orders/ORD-NOPE/again") -eq 404 -and @(Invoke-RestMethod -Uri "$BaseUrl/orders?limit=200" -Headers $auth | ForEach-Object { $_ } | Where-Object { $_.customerEmail -eq $agBody.customerEmail }).Count -eq 2)

Write-Host "`n63. Tags on orders"
$tgTag = "e2e-tag-$(Get-Random -Maximum 99999999)"
$tgOrder = New-Order @{ customerEmail = "tags-$(Get-Random -Maximum 99999999)@example.com"; amount = 40; items = $item }
Wait-Order $tgOrder { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
function Add-Tag($orderId, $tag) { @(Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders/$orderId/tags" -Headers $auth -ContentType "application/json" -Body (@{ tag = $tag } | ConvertTo-Json) | ForEach-Object { $_ }) }
Add-Tag $tgOrder "Call back" | Out-Null
Add-Tag $tgOrder "#$($tgTag.ToUpper())" | Out-Null
$tg = @(Add-Tag $tgOrder $tgTag.Replace("-", " "))
Check "the same tag written three ways is one tag" ($tg.Count -eq 2 -and $tg -contains "call-back" -and $tg -contains $tgTag)
$tgAll = @(Invoke-RestMethod -Uri "$BaseUrl/order-tags" -Headers $auth | ForEach-Object { $_ })
$tgOrders = @(Invoke-RestMethod -Uri "$BaseUrl/order-tags/$tgTag/orders" -Headers $auth | ForEach-Object { $_ })
Check "a tag finds its orders and counts them" (($tgAll | Where-Object { $_.tag -eq $tgTag }).orders -eq 1 -and $tgOrders.Count -eq 1 -and $tgOrders[0].orderId -eq $tgOrder)
$tgFind = Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders/tags/find" -Headers $auth -ContentType "application/json" -Body (@{ orderIds = @($tgOrder, "ORD-NOPE") } | ConvertTo-Json)
Check "the order list gets the tags of its orders, only where there are any" (@($tgFind.PSObject.Properties).Count -eq 1 -and @($tgFind.$tgOrder).Count -eq 2)
Post-Action $tgOrder "delivery-confirmed"
Check "removed once, then 404; not a tag: 400; unknown order: 404" ((Get-StatusCode DELETE "$BaseUrl/orders/$tgOrder/tags/$tgTag") -eq 204 -and (Get-StatusCode DELETE "$BaseUrl/orders/$tgOrder/tags/$tgTag") -eq 404 -and (Get-StatusCode POST "$BaseUrl/orders/$tgOrder/tags" '{"tag":"a<b"}') -eq 400 -and (Get-StatusCode POST "$BaseUrl/orders/ORD-NOPE/tags" '{"tag":"x"}') -eq 404)
Get-StatusCode DELETE "$BaseUrl/orders/$tgOrder/tags/call-back" | Out-Null

Write-Host "`n64. Import orders from a CSV file"
$imRun = Get-Random -Maximum 99999999
function Send-Csv($path, $text) {
  try { $r = Invoke-WebRequest -UseBasicParsing -Method Post -Uri "$BaseUrl$path" -Headers $auth -ContentType "text/csv" -Body ([Text.Encoding]::UTF8.GetBytes($text)); return @{ code = [int]$r.StatusCode; report = ($r.Content | ConvertFrom-Json) } }
  catch { return @{ code = [int]$_.Exception.Response.StatusCode; report = $null } }
}
$imCsv = "customerEmail,amount,items,customerTier,shippingCountry,shippingAddress`nimport-$imRun@example.com,25.50,SKU-1:2,VIP,AT,`"Ring 1, Wien`"`nimport-$imRun@example.com,30,SKU-1,VIP,DE,"
$im = Send-Csv "/orders/import/check" $imCsv
Check "the check reports both lines as ready and places nothing" ($im.code -eq 200 -and $im.report.ready -eq 2 -and (Get-StatusCode GET "$BaseUrl/orders/$($im.report.results[0].orderId)") -eq 404)
$imBad = Send-Csv "/orders/import" "$imCsv`nnot-an-email,ten,SKU-1,,,"
Check "one wrong line: 422 and still no order" ($imBad.code -eq 422 -and (Get-StatusCode GET "$BaseUrl/orders/$($im.report.results[0].orderId)") -eq 404)
$im = Send-Csv "/orders/import" $imCsv
$imIds = @($im.report.results | ForEach-Object { $_.orderId })
$imO = $null; foreach ($id in $imIds) { $imO = Wait-Order $id { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } }
$imO = Get-Order $imIds[0]
Check "both orders run; source, items and delivery are from the file" ($im.code -eq 200 -and $im.report.placed -eq 2 -and $imO.order.source -eq "import" -and [double]$imO.order.amount -eq 25.5 -and $imO.reservations[0].quantity -eq 2 -and $imO.order.shipping.country -eq "AT")
$imAgain = Send-Csv "/orders/import" $imCsv
Check "the same file again places nothing" ($imAgain.code -eq 200 -and $imAgain.report.alreadyImported -eq 2 -and $imAgain.report.placed -eq 0)
foreach ($id in $imIds) { Post-Action $id "delivery-confirmed" }
Check "an unknown column is 400; a body that isn't CSV is 415" ((Send-Csv "/orders/import" "customerEmail,amount,items,colour`na@example.com,1,SKU-1,red").code -eq 400 -and (Get-StatusCode POST "$BaseUrl/orders/import" '{"a":1}') -eq 415)

Write-Host "`n65. Sales report"
$slMail = "sales-$(Get-Random -Maximum 99999999)@example.com"
function Get-Sales($query) { Invoke-RestMethod -Uri "$BaseUrl/reports/sales?$query" -Headers $auth }
$sl0 = Get-Sales "days=2"
$slOrder = New-Order @{ customerEmail = $slMail; customerTier = "VIP"; amount = 200; shippingCountry = "JP"; items = $item }
Wait-Order $slOrder { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
$sl1 = Get-Sales "days=2"
Check "a running order counts, its money does not yet" ($sl1.now.orders -ge $sl0.now.orders + 1 -and @($sl1.customers | Where-Object { $_.name -eq $slMail }).Count -eq 0)
Post-Action $slOrder "delivery-confirmed"
$slO = Wait-Order $slOrder { param($o) $o.order.status -eq "COMPLETED" }
$slPaid = if ($null -ne $slO.order.total) { [double]$slO.order.total } else { [double]$slO.order.amount }
$sl2 = Get-Sales "days=2"
$slJp = [double]($sl2.countries | Where-Object { $_.name -eq "JP" }).revenue - [double]($sl1.countries | Where-Object { $_.name -eq "JP" }).revenue
Check "once delivered, its $slPaid EUR are in the revenue of its country" ([math]::Abs($slJp - $slPaid) -lt 0.01)
$slSum = ($sl2.days | ForEach-Object { [double]$_.revenue } | Measure-Object -Sum).Sum
Check "the days add up to the total, and so do the tiers" (@($sl2.days).Count -eq 2 -and [math]::Abs($slSum - [double]$sl2.now.revenue) -lt 0.01 -and [math]::Abs((($sl2.tiers | ForEach-Object { [double]$_.revenue } | Measure-Object -Sum).Sum) - [double]$sl2.now.revenue) -lt 0.01)
Check "0 days and an unknown time zone are 400" ((Get-StatusCode GET "$BaseUrl/reports/sales?days=0") -eq 400 -and (Get-StatusCode GET "$BaseUrl/reports/sales?zone=Mars") -eq 400)

Write-Host "`n66. Why orders come back"
$rrSku = "E2E-RR-$(Get-Random -Maximum 99999999)"
Invoke-RestMethod -Method Put -Uri "$BaseUrl/inventory/$rrSku" -Headers $auth -ContentType "application/json" -Body '{"name":"E2E product (returns)","stock":20,"reorderLevel":0,"reorderQuantity":0}' | Out-Null
function Get-ReturnsReport { Invoke-RestMethod -Uri "$BaseUrl/reports/returns?days=1&limit=100" -Headers $auth }
$rr0 = Get-ReturnsReport
$rrIds = 1..2 | ForEach-Object { New-Order @{ customerEmail = "returns-$(Get-Random -Maximum 99999999)@example.com"; customerTier = "VIP"; amount = 30; items = @(@{ sku = $rrSku; quantity = 3 }) } }
foreach ($id in $rrIds) { Wait-Order $id { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null; Post-Action $id "delivery-confirmed" }
foreach ($id in $rrIds) { Wait-Order $id { param($o) $o.order.status -eq "COMPLETED" } | Out-Null }
$rrRet = (Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders/$($rrIds[0])/returns" -Headers $auth -ContentType "application/json" -Body '{"reason":"NOT_AS_DESCRIBED"}').returnId
$rrBy = (Get-Date).AddSeconds(60)
do { Start-Sleep -Milliseconds 1000; $rrCode = Get-StatusCode POST "$BaseUrl/returns/$rrRet/item-received" } while ($rrCode -ge 400 -and (Get-Date) -lt $rrBy)
$rr1 = Get-ReturnsReport
$rrOpen = $rr1.reasons | Where-Object { $_.reason -eq "NOT_AS_DESCRIBED" }
Check "an open return is listed, but doesn't count against the product yet" ($rr1.delivered -ge $rr0.delivered + 2 -and $rrOpen.open -ge 1 -and @($rr1.products | Where-Object { $_.sku -eq $rrSku }).Count -eq 0)
do { Start-Sleep -Milliseconds 1000; $rrCode = Get-StatusCode POST "$BaseUrl/returns/$rrRet/inspection" '{"accepted":true,"condition":"AS_NEW"}' } while ($rrCode -ge 400 -and (Get-Date) -lt $rrBy)
do { Start-Sleep -Milliseconds 1000; $rr2 = Get-ReturnsReport; $rrP = $rr2.products | Where-Object { $_.sku -eq $rrSku } } while (-not $rrP -and (Get-Date) -lt $rrBy)
Check "once refunded: 3 of 6 units came back (50%), with the reason" ($rrP.delivered -eq 6 -and $rrP.returned -eq 3 -and [double]$rrP.rate -eq 50 -and $rrP.topReason -eq "NOT_AS_DESCRIBED" -and $rr2.refunded -eq $rr1.refunded + 1)
Check "0 days is 400" ((Get-StatusCode GET "$BaseUrl/reports/returns?days=0") -eq 400)

Write-Host "`n67. Suppliers compared"
$scSku = "E2E-SC-$(Get-Random -Maximum 99999999)"
Invoke-RestMethod -Method Put -Uri "$BaseUrl/inventory/$scSku" -Headers $auth -ContentType "application/json" -Body '{"name":"E2E product (scorecard)","stock":5,"reorderLevel":1,"reorderQuantity":4}' | Out-Null
function Get-Scorecard { Invoke-RestMethod -Uri "$BaseUrl/suppliers/scorecard?days=1" -Headers $auth }
$sc0 = Get-Scorecard
Invoke-RestMethod -Method Post -Uri "$BaseUrl/inventory/$scSku/restock" -Headers $auth | Out-Null
$scBy = (Get-Date).AddSeconds(60)
do { Start-Sleep -Milliseconds 1000; $scQ = @(Invoke-RestMethod -Uri "$BaseUrl/quotes?limit=5&sku=$scSku" -Headers $auth | ForEach-Object { $_ })[0] } while ((-not $scQ -or $scQ.status -ne "ORDERED") -and (Get-Date) -lt $scBy)
$sc = Get-Scorecard
$scWon0 = ($sc0.suppliers | Where-Object { $_.supplier -eq $scQ.chosenSupplier }).won
$scWon = $sc.suppliers | Where-Object { $_.supplier -eq $scQ.chosenSupplier }
$scTotal = [double]($scQ.quotes | Where-Object { $_.supplier -eq $scQ.chosenSupplier }).total
Check "a restock adds an order to $($scQ.chosenSupplier) and its $scTotal EUR to the spending" ($scQ.status -eq "ORDERED" -and $scWon.won -ge $scWon0 + 1 -and $sc.requests -ge $sc0.requests + 1 -and [double]$sc.spent -ge [double]$sc0.spent + $scTotal - 0.01)
Check "every supplier is compared; each was asked in every request" (@($sc.suppliers).Count -eq 3 -and @($sc.suppliers | Where-Object { $_.asked -ne $sc.requests -or $_.inTime + $_.late + $_.noAnswer -ne $_.asked }).Count -eq 0)
Check "0 days is 400" ((Get-StatusCode GET "$BaseUrl/suppliers/scorecard?days=0") -eq 400)

Write-Host "`n68. Fraud blocklist"
$blDomain = "e2e-$(Get-Random -Maximum 99999999).example"
function Add-Blocklist($body) { Invoke-RestMethod -Method Post -Uri "$BaseUrl/fraud/blocklist" -Headers $auth -ContentType "application/json" -Body ($body | ConvertTo-Json) }
$blDom = Add-Blocklist @{ value = "@$($blDomain.ToUpper())"; action = "BLOCK"; reason = "E2E: chargebacks"; days = 1 }
$blVip = Add-Blocklist @{ value = "boss@$blDomain"; action = "FLAG"; reason = "E2E: real customer, check by hand" }
Check "a domain and an address at it are on the list, both written in lower case" ($blDom.value -eq $blDomain -and $blDom.expiresAt -and $blVip.value -eq "boss@$blDomain" -and $blVip.kind -eq "ADDRESS")
$blBlocked = New-Order @{ customerEmail = "someone@$blDomain"; amount = 40; items = $item }
$blWatched = New-Order @{ customerEmail = "boss@$blDomain"; amount = 40; items = $item }
$blO = Wait-Order $blBlocked { param($o) $o.order.status -eq "REJECTED" }
Check "an order from the domain is blocked, with the entry's reason" ($blO.order.status -eq "REJECTED" -and $blO.order.lastNotification -eq "ORDER_BLOCKED" -and "$($blO.order.fraudChecks.reason)" -like "*chargebacks*")
$blW = Wait-Order $blWatched { param($o) Has-Step $o "UserTask_ApproveOrder" }
Check "the address wins over its domain: watched, so it waits for approval" ((Has-Step $blW "UserTask_ApproveOrder") -and $blW.order.status -ne "REJECTED")
Post-Action $blWatched "cancel"
$blList = @(Invoke-RestMethod -Uri "$BaseUrl/fraud/blocklist" -Headers $auth | ForEach-Object { $_ })
Check "the entries count what they caught; the configured domain is listed first" ($blList[0].builtIn -and ($blList | Where-Object { $_.entryId -eq $blDom.entryId }).hits -eq 1 -and ($blList | Where-Object { $_.entryId -eq $blDom.entryId }).lastOrderId -eq $blBlocked)
Check "the same value twice is 409, a wrong value 400; removed once, then 404" ((Get-StatusCode POST "$BaseUrl/fraud/blocklist" (@{ value = $blDomain; action = "FLAG"; reason = "x" } | ConvertTo-Json)) -eq 409 -and (Get-StatusCode POST "$BaseUrl/fraud/blocklist" '{"value":"no domain","action":"BLOCK","reason":"x"}') -eq 400 -and (Get-StatusCode DELETE "$BaseUrl/fraud/blocklist/$($blDom.entryId)") -eq 204 -and (Get-StatusCode DELETE "$BaseUrl/fraud/blocklist/$($blDom.entryId)") -eq 404)
Get-StatusCode DELETE "$BaseUrl/fraud/blocklist/$($blVip.entryId)" | Out-Null

Write-Host "`n69. Back-in-stock waitlist"
$wlSku = "E2E-WL-$(Get-Random -Maximum 99999999)"
function Set-WlStock($stock) { Invoke-RestMethod -Method Put -Uri "$BaseUrl/inventory/$wlSku" -Headers $auth -ContentType "application/json" -Body (@{ name = "E2E product (waitlist)"; stock = $stock; reorderLevel = 0; reorderQuantity = 5 } | ConvertTo-Json) | Out-Null }
function Join-Wl($email) { Invoke-RestMethod -Method Post -Uri "$BaseUrl/waitlist" -Headers $auth -ContentType "application/json" -Body (@{ sku = $wlSku; email = $email; days = 7 } | ConvertTo-Json) }
function Wait-Wl($id, [scriptblock]$condition) {
  $by = (Get-Date).AddSeconds(60)
  do { $w = Invoke-RestMethod -Uri "$BaseUrl/waitlist/$id" -Headers $auth; if (& $condition $w) { return $w }; Start-Sleep -Milliseconds 1000 } while ((Get-Date) -lt $by)
  return $w
}
Set-WlStock 0
$wlA = Join-Wl "wl-a-$(Get-Random)@example.com"
$wlB = Join-Wl "wl-b-$(Get-Random)@example.com"
Check "two customers wait, each with its own instance" ($wlA.status -eq "WAITING" -and $wlA.processInstanceKey -and $wlB.processInstanceKey -and $wlA.processInstanceKey -ne $wlB.processInstanceKey)
Check "the same address twice is 409, a product in stock too (after it is back)" ((Get-StatusCode POST "$BaseUrl/waitlist" (@{ sku = $wlSku; email = $wlA.customerEmail } | ConvertTo-Json)) -eq 409 -and (Get-StatusCode POST "$BaseUrl/waitlist" (@{ sku = "NO-SUCH-$wlSku"; email = "x@example.com" } | ConvertTo-Json)) -eq 404)
$wlA1 = Wait-Wl $wlA.waitlistId { param($w) $w.lastNotification -eq "WAITLIST_JOINED" }
Invoke-RestMethod -Method Delete -Uri "$BaseUrl/waitlist/$($wlB.waitlistId)" -Headers $auth | Out-Null
$wlB1 = Wait-Wl $wlB.waitlistId { param($w) $w.status -eq "LEFT" }
Check "a confirmation is sent; leaving ends the other wait without a message" ($wlA1.lastNotification -eq "WAITLIST_JOINED" -and $wlB1.status -eq "LEFT" -and @(Invoke-RestMethod -Uri "$BaseUrl/waitlist/$($wlB.waitlistId)/notifications" -Headers $auth | Where-Object { $_.template -eq "WAITLIST_LEFT" }).Count -eq 0)
Set-WlStock 3
$wlA2 = Wait-Wl $wlA.waitlistId { param($w) $w.status -eq "NOTIFIED" }
$wlMsgs = @(Invoke-RestMethod -Uri "$BaseUrl/waitlist/$($wlA.waitlistId)/notifications" -Headers $auth | ForEach-Object { $_.template })
Check "back in stock: the waiting customer is told (3 in stock then)" ($wlA2.status -eq "NOTIFIED" -and $wlA2.stockWhenBack -eq 3 -and ($wlMsgs -join ",") -eq "WAITLIST_JOINED,BACK_IN_STOCK")
$wlList = Invoke-RestMethod -Uri "$BaseUrl/waitlist?sku=$wlSku" -Headers $auth
Check "joining while in stock is 409; leaving a finished wait 409; the list has both" ((Get-StatusCode POST "$BaseUrl/waitlist" (@{ sku = $wlSku; email = "late@example.com" } | ConvertTo-Json)) -eq 409 -and (Get-StatusCode DELETE "$BaseUrl/waitlist/$($wlA.waitlistId)") -eq 409 -and @($wlList.entries).Count -eq 2)

Write-Host "`n70. Customer feedback after delivery"
function Wait-Feedback($orderId, [scriptblock]$condition) {
  $by = (Get-Date).AddSeconds(90)
  do {
    try { $f = Invoke-RestMethod -Uri "$BaseUrl/orders/$orderId/feedback" -Headers $auth; if (& $condition $f) { return $f } } catch { $f = $null }
    Start-Sleep -Milliseconds 1500
  } while ((Get-Date) -lt $by)
  return $f
}
$fbMeh = New-Order @{ customerEmail = "fb-meh-$(Get-Random)@example.com"; amount = 30; items = $item }
$fbBad = New-Order @{ customerEmail = "fb-bad-$(Get-Random)@example.com"; amount = 30; items = $item }
foreach ($id in @($fbMeh, $fbBad)) { Wait-Order $id { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null; Post-Action $id "delivery-confirmed" }
$fbO1 = Wait-Order $fbMeh { param($o) $o.order.status -eq "COMPLETED" }
$fbO2 = Wait-Order $fbBad { param($o) $o.order.status -eq "COMPLETED" }
$fb1 = Wait-Feedback $fbMeh { param($f) $f.status -eq "ASKED" }
$fb2 = Wait-Feedback $fbBad { param($f) $f.status -eq "ASKED" }
Check "a delivered order starts feedback-process, which asks the customer" ($fbO1.order.status -eq "COMPLETED" -and $fb1.status -eq "ASKED" -and $fb1.processInstanceKey -and $fb2.status -eq "ASKED")
Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders/$fbMeh/feedback" -Headers $auth -ContentType "application/json" -Body '{"rating":3,"comment":"E2E: late"}' | Out-Null
Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders/$fbBad/feedback" -Headers $auth -ContentType "application/json" -Body '{"rating":1,"comment":"E2E: broken"}' | Out-Null
$fb1 = Wait-Feedback $fbMeh { param($f) $f.followUp }
$fb2 = Wait-Feedback $fbBad { param($f) $f.followUp }
$fbCode = Invoke-RestMethod -Uri "$BaseUrl/promo-codes/$($fb1.promoCode)" -Headers $auth
Check "3 stars: DMN says apology, with a single-use 10% code" ($fb1.followUp -eq "APOLOGY" -and $fb1.promoCode -eq ("SORRY-" + $fbMeh.Substring(4)) -and $fbCode.value -eq 10 -and $fbCode.maxRedemptions -eq 1)
Check "1 star: a support case is opened (support-case runs)" ($fb2.followUp -eq "CASE" -and $fb2.caseId -and ($fbCase = (Invoke-RestMethod -Uri "$BaseUrl/support-cases/$($fb2.caseId)" -Headers $auth).case).orderId -eq $fbBad -and $fbCase.processInstanceKey)
$fbMsgs = @(Invoke-RestMethod -Uri "$BaseUrl/orders/$fbMeh/feedback/notifications" -Headers $auth | ForEach-Object { $_.template })
Check "the customer got the question, then the apology; a second answer is 409, 6 stars 400" (($fbMsgs -join ",") -eq "FEEDBACK_REQUEST,FEEDBACK_APOLOGY" -and (Get-StatusCode POST "$BaseUrl/orders/$fbMeh/feedback" '{"rating":5}') -eq 409 -and (Get-StatusCode POST "$BaseUrl/orders/$fbMeh/feedback" '{"rating":6}') -eq 400)
Invoke-RestMethod -Method Post -Uri "$BaseUrl/support-cases/$($fb2.caseId)/steps" -Headers $auth -ContentType "application/json" -Body '{"kind":"CLOSE","note":"E2E: done"}' | Out-Null

Write-Host "`n71. Model check of the BPMN and DMN files"
$mc = Invoke-RestMethod -Uri "$BaseUrl/ops/model-check" -Headers $auth
Check "every BPMN file is read; no errors" (@($mc.files) -contains "feedback-process.bpmn" -and $mc.processes -ge 10 -and $mc.workers -gt 30 -and $mc.counts.ERROR -eq 0)
$mcWarn = Invoke-RestMethod -Uri "$BaseUrl/ops/model-check?severity=WARNING" -Headers $auth
Check "filtered by severity, the counts stay whole" (@($mcWarn.findings).Count -eq $mcWarn.counts.WARNING -and @($mcWarn.findings | Where-Object { $_.severity -ne "WARNING" }).Count -eq 0 -and $mcWarn.counts.INFO -eq $mc.counts.INFO)
Check "an unknown severity is 400" ((Get-StatusCode GET "$BaseUrl/ops/model-check?severity=FATAL") -eq 400)

Write-Host "`n72. Light and dark theme"
$thHtml = (Invoke-WebRequest -UseBasicParsing -Uri "$BaseUrl/" -Headers $auth).Content
$thCss = (Invoke-WebRequest -UseBasicParsing -Uri "$BaseUrl/dashboard.css" -Headers $auth).Content
Check "the header has the theme button; the CSS has a light, a dark and a system theme" ($thHtml -match 'id="themeBtn"' -and $thCss -match ':root\[data-theme="dark"\]' -and $thCss -match ':root\[data-theme="light"\]' -and $thCss -match 'prefers-color-scheme: dark\) \{\s*:root:not\(\[data-theme="light"\]\)')

Write-Host "`n73. Customer tracking page (signed link, no login)"
$trEmail = "track-$(Get-Random)@example.com"
$trOrder = New-Order @{ customerEmail = $trEmail; amount = 30; items = $item }
$trLink = Invoke-RestMethod -Uri "$BaseUrl/orders/$trOrder/tracking-link" -Headers $auth
function Get-Anon($url) { try { $r = Invoke-WebRequest -UseBasicParsing -Uri $url; return @{ code = [int]$r.StatusCode; body = $r.Content } } catch { return @{ code = [int]$_.Exception.Response.StatusCode; body = "" } } }
$trEarly = Invoke-RestMethod -Uri "$BaseUrl/track/$trOrder`?t=$($trLink.token)"
Check "the link opens without a login and shows where the order is, without the e-mail" ($trLink.path -eq "/track.html?order=$trOrder&t=$($trLink.token)" -and $trEarly.orderId -eq $trOrder -and $trEarly.stage -ge 0 -and -not $trEarly.ended -and ($trEarly | ConvertTo-Json -Depth 5) -notmatch [regex]::Escape($trEmail))
Wait-Order $trOrder { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
Post-Action $trOrder "delivery-confirmed"
Wait-Order $trOrder { param($o) $o.order.status -eq "COMPLETED" } | Out-Null
$trDone = Invoke-RestMethod -Uri "$BaseUrl/track/$trOrder`?t=$($trLink.token)"
Check "delivered: stage 3 of 3, with the carrier and the messages the customer got" ($trDone.stage -eq 3 -and $trDone.ended -and $trDone.label -eq "Delivered" -and $trDone.deliveredAt -and $trDone.carrier -and @($trDone.updates | Where-Object { $_.text -like "*was delivered*" }).Count -eq 1)
Check "a wrong token, or the token of another order, is 404; the page needs no login, the staff link does" ((Get-Anon "$BaseUrl/track/$trOrder`?t=AAAAAAAAAAAAAAAA").code -eq 404 -and (Get-Anon "$BaseUrl/track/ORD-NOPE`?t=$($trLink.token)").code -eq 404 -and (Get-Anon "$BaseUrl/track.html").code -eq 200 -and (Get-Anon "$BaseUrl/track.js").code -eq 200 -and (Get-Anon "$BaseUrl/orders/$trOrder/tracking-link").code -eq 401)

Write-Host "`n74. Possible duplicate orders"
$dupEmail = "dup-$(Get-Random)@example.com"
$dup1 = New-Order @{ customerEmail = $dupEmail; amount = 33; items = $item }
$dup2 = New-Order @{ customerEmail = $dupEmail.ToUpper(); amount = 33; items = $item }
$dupOther = New-Order @{ customerEmail = $dupEmail; amount = 34; items = $item }
Wait-Order $dup2 { param($o) $o.order.status -ne "RECEIVED" } | Out-Null
$dupR = Invoke-RestMethod -Uri "$BaseUrl/orders/duplicates?days=1&withinMinutes=10" -Headers $auth
$dupG = @($dupR.groups | Where-Object { $_.customerEmail -eq $dupEmail })
Check "the same customer and amount minutes apart is one group, the other amount isn't in it" ($dupG.Count -eq 1 -and (@($dupG[0].orders.orderId) -join ",") -eq "$dup1,$dup2" -and $dupG[0].sameItems -and @($dupR.groups.orders.orderId) -notcontains $dupOther)
Post-Action $dup2 "cancel"
$dupO = Wait-Order $dup2 { param($o) $o.order.status -eq "CANCELLED" }
Check "the extra order can be cancelled; bad periods are 400" ($dupO.order.status -eq "CANCELLED" -and (Get-StatusCode GET "$BaseUrl/orders/duplicates?days=0") -eq 400 -and (Get-StatusCode GET "$BaseUrl/orders/duplicates?withinMinutes=2000") -eq 400)
foreach ($id in @($dup1, $dupOther)) { Wait-Order $id { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null; Post-Action $id "delivery-confirmed" }

Write-Host "`n75. Customer segments"
$segEmail = "seg-$(Get-Random)@example.com"
$segOrder = New-Order @{ customerEmail = $segEmail; amount = 21; items = $item }
Wait-Order $segOrder { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
Post-Action $segOrder "delivery-confirmed"
Wait-Order $segOrder { param($o) $o.order.status -eq "COMPLETED" } | Out-Null
$segR = Invoke-RestMethod -Uri "$BaseUrl/customers/segments?members=500" -Headers $auth
$segMe = @($segR.segments | ForEach-Object { $s = $_.segment; $_.members | Where-Object { $_.email -eq $segEmail } | ForEach-Object { [pscustomobject]@{ segment = $s; m = $_ } } })
Check "a customer who just bought once is scored, most recent fifth, in one segment" ($segMe.Count -eq 1 -and $segMe[0].m.orders -eq 1 -and $segMe[0].m.r -eq 5 -and $segMe[0].m.daysSince -eq 0 -and @("NEW", "PROMISING", "CHAMPIONS") -contains $segMe[0].segment)
$segSum = ($segR.segments | Measure-Object -Property customers -Sum).Sum
Check "every customer is in exactly one of the seven segments; bad periods are 400" ($segR.segments.Count -eq 7 -and $segSum -eq $segR.customers -and (Get-StatusCode GET "$BaseUrl/customers/segments?days=1") -eq 400 -and (Get-StatusCode GET "$BaseUrl/customers/segments?members=999") -eq 400)

Write-Host "`n76. Change history"
$actEmail = "act-$(Get-Random)@example.com"
$actOrder = New-Order @{ customerEmail = $actEmail; amount = 22; items = $item }
Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders/$actOrder/tags" -Headers $auth -ContentType "application/json" -Body '{"tag":"activity-check"}' | Out-Null
$actBad = Get-StatusCode POST "$BaseUrl/orders/$actOrder/approval"
Invoke-RestMethod -Method Post -Uri "$BaseUrl/promotions/quote" -Headers $auth -ContentType "application/json" -Body (@{ customerEmail = $actEmail; amount = 22; items = $item } | ConvertTo-Json -Depth 5) | Out-Null
$actR = Invoke-RestMethod -Uri "$BaseUrl/activity?q=$actOrder&limit=50" -Headers $auth
$actPatterns = @($actR.entries | ForEach-Object { "$($_.method) $($_.pattern) $($_.status)" })
Check "placing the order and tagging it are in the history, about the order, by the API user" ($actPatterns -contains "POST /orders 201" -and $actPatterns -contains "POST /orders/{orderId}/tags 200" -and @($actR.entries | Where-Object { $_.subject -ne $actOrder -or $_.user -ne "api" -or $_.client -ne "api" }).Count -eq 0)
$actFailed = Invoke-RestMethod -Uri "$BaseUrl/activity?q=$actOrder&failed=true" -Headers $auth
$actQuotes = Invoke-RestMethod -Uri "$BaseUrl/activity?q=promotions/quote&limit=5" -Headers $auth
Check "a refused change is there with its status; a quote, which only reads, isn't" ($actBad -ge 400 -and @($actFailed.entries).Count -ge 1 -and @($actFailed.entries | Where-Object { $_.status -lt 400 }).Count -eq 0 -and @($actQuotes.entries).Count -eq 0 -and (Get-StatusCode GET "$BaseUrl/activity?limit=501") -eq 400)
Wait-Order $actOrder { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
Post-Action $actOrder "delivery-confirmed"

Write-Host "`n77. User task wait times"
$ttR = Invoke-RestMethod -Uri "$BaseUrl/ops/task-times?days=30" -Headers $auth
$ttKinds = @($ttR.kinds)
$ttOk = $true
foreach ($k in $ttKinds) { if ($k.completed -gt 0 -and ($null -eq $k.typicalSeconds -or $k.slowSeconds -lt $k.typicalSeconds)) { $ttOk = $false }; if ($k.unassigned -gt $k.open -or $k.overdue -gt $k.open) { $ttOk = $false } }
$ttSum = ($ttKinds | Measure-Object -Property completed -Sum).Sum
$ttOpen = ($ttKinds | Measure-Object -Property open -Sum).Sum
Check "per kind of task: finished and open add up, 9 in 10 is never below typical" ($ttKinds.Count -ge 1 -and $ttOk -and $ttSum -eq $ttR.completed -and $ttOpen -eq $ttR.open -and @($ttKinds | Where-Object { @("order-process", "return-process", "support-case", "stock-count") -notcontains $_.processId }).Count -eq 0)
Check "an approval task is among them; bad periods are 400" (@($ttKinds.elementId) -contains "UserTask_ApproveOrder" -and (Get-StatusCode GET "$BaseUrl/ops/task-times?days=0") -eq 400 -and (Get-StatusCode GET "$BaseUrl/ops/task-times?days=91") -eq 400)

Write-Host "`n78. Scheduled orders (scheduled-order)"
$scEmail = "sched-$(Get-Random)@example.com"
$scBody = @{ placeAt = (Get-Date).ToUniversalTime().AddSeconds(15).ToString("o"); order = @{ customerEmail = $scEmail; amount = 27; items = $item } } | ConvertTo-Json -Depth 6
$sc = Invoke-RestMethod -Method Post -Uri "$BaseUrl/scheduled-orders" -Headers $auth -ContentType "application/json" -Body $scBody
$scCancelBody = @{ placeAt = (Get-Date).ToUniversalTime().AddHours(2).ToString("o"); order = @{ customerEmail = $scEmail; amount = 28; items = $item } } | ConvertTo-Json -Depth 6
$scLater = Invoke-RestMethod -Method Post -Uri "$BaseUrl/scheduled-orders" -Headers $auth -ContentType "application/json" -Body $scCancelBody
Check "scheduling answers at once: waiting, with a process instance, nothing ordered yet" ($sc.status -eq "SCHEDULED" -and $sc.processInstanceKey -and -not $sc.orderId -and $sc.scheduleId -match '^SCH-' -and @(Invoke-RestMethod -Uri "$BaseUrl/orders?limit=50" -Headers $auth | ForEach-Object { $_ } | Where-Object { $_.customerEmail -eq $scEmail }).Count -eq 0)
$scDone = $null
for ($i = 0; $i -lt 40; $i++) { Start-Sleep -Seconds 1; $scDone = Invoke-RestMethod -Uri "$BaseUrl/scheduled-orders/$($sc.scheduleId)" -Headers $auth; if ($scDone.status -ne "SCHEDULED") { break } }
$scOrder = if ($scDone.orderId) { Invoke-RestMethod -Uri "$BaseUrl/orders/$($scDone.orderId)" -Headers $auth } else { $null }
Check "at placeAt Camunda's timer places the order, source scheduled" ($scDone.status -eq "PLACED" -and $scOrder.order.source -eq "scheduled" -and $scOrder.order.customerEmail -eq $scEmail)
$scC = Invoke-WebRequest -UseBasicParsing -Method Post -Uri "$BaseUrl/scheduled-orders/$($scLater.scheduleId)/cancel" -Headers $auth
$scGone = $null
for ($i = 0; $i -lt 20; $i++) { Start-Sleep -Seconds 1; $scGone = Invoke-RestMethod -Uri "$BaseUrl/scheduled-orders/$($scLater.scheduleId)" -Headers $auth; if ($scGone.status -ne "SCHEDULED") { break } }
Check "cancelled before its time: no order, a second cancel is 409; too soon is 400" ([int]$scC.StatusCode -eq 202 -and $scGone.status -eq "CANCELLED" -and -not $scGone.orderId -and (Get-StatusCode POST "$BaseUrl/scheduled-orders/$($scLater.scheduleId)/cancel") -eq 409 -and (Get-StatusCode POST "$BaseUrl/scheduled-orders" (@{ placeAt = (Get-Date).ToUniversalTime().ToString("o"); order = @{ customerEmail = $scEmail; amount = 5; items = $item } } | ConvertTo-Json -Depth 6)) -eq 400)
if ($scDone.orderId) { Wait-Order $scDone.orderId { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null; Post-Action $scDone.orderId "delivery-confirmed" }

Write-Host "`n79. Outgoing webhooks (webhook-delivery)"
$whName = "e2e-$(Get-Random)"
$wh = Invoke-RestMethod -Method Post -Uri "$BaseUrl/webhooks" -Headers $auth -ContentType "application/json" -Body (@{ url = "$BaseUrl/webhook-test/$whName`?failFirst=2"; events = @("ORDER_COMPLETED") } | ConvertTo-Json)
Check "a webhook is added with a secret shown once; bad URLs are 400" ($wh.secret.Length -eq 48 -and $wh.events -contains "ORDER_COMPLETED" -and @(Invoke-RestMethod -Uri "$BaseUrl/webhooks" -Headers $auth | ForEach-Object { $_ } | Where-Object { $_.endpointId -eq $wh.endpointId -and -not $_.secret }).Count -eq 1 -and (Get-StatusCode POST "$BaseUrl/webhooks" (@{ url = "ftp://x.example/y" } | ConvertTo-Json)) -eq 400)
$whOrder = New-Order @{ customerEmail = "webhook-$(Get-Random)@example.com"; amount = 23; items = $item }
Wait-Order $whOrder { param($o) Has-Step $o "ReceiveTask_AwaitDelivery" } | Out-Null
Post-Action $whOrder "delivery-confirmed"
Wait-Order $whOrder { param($o) $o.order.status -eq "COMPLETED" } | Out-Null
$whD = $null
for ($i = 0; $i -lt 45; $i++) { Start-Sleep -Seconds 1; $whD = Invoke-RestMethod -Uri "$BaseUrl/webhooks/deliveries?endpointId=$($wh.endpointId)" -Headers $auth | ForEach-Object { $_ } | Where-Object { $_.subjectId -eq $whOrder } | Select-Object -First 1; if ($whD -and $whD.status -ne "PENDING") { break } }
$whGot = @(Invoke-RestMethod -Uri "$BaseUrl/webhook-test/$whName" -Headers $auth | ForEach-Object { $_ })
Check "the completed order reaches the URL: two 503s, waits, then delivered on attempt 3" ($whD.status -eq "DELIVERED" -and $whD.attempts -eq 3 -and $whD.event -eq "ORDER_COMPLETED" -and $whD.processInstanceKey -and $whGot.Count -eq 3 -and @($whGot | Where-Object { $_.answered -eq 503 }).Count -eq 2 -and @($whGot | Where-Object { -not $_.signed }).Count -eq 0)
$whBody = ($whGot | Where-Object { $_.answered -eq 204 } | Select-Object -First 1).body
Check "only the events it wants, signed body without the e-mail; stopping it is 204" ($whBody -match '"event":"ORDER_COMPLETED"' -and $whBody -notmatch "@example.com" -and @($whGot | Where-Object { $_.event -ne "ORDER_COMPLETED" }).Count -eq 0 -and (Get-StatusCode DELETE "$BaseUrl/webhooks/$($wh.endpointId)") -eq 204)

Write-Host "`n80. Stock count (stock-count)"
$cntSku = "CNT-$(Get-Random)"
Invoke-RestMethod -Method Put -Uri "$BaseUrl/inventory/$cntSku" -Headers $auth -ContentType "application/json" -Body (@{ name = "Count test"; stock = 20; reorderLevel = 1; reorderQuantity = 5 } | ConvertTo-Json) | Out-Null
$cntSku2 = "CNT-$(Get-Random)"
Invoke-RestMethod -Method Put -Uri "$BaseUrl/inventory/$cntSku2" -Headers $auth -ContentType "application/json" -Body (@{ name = "Count test 2"; stock = 10; reorderLevel = 1; reorderQuantity = 5 } | ConvertTo-Json) | Out-Null
$cnt = Invoke-RestMethod -Method Post -Uri "$BaseUrl/stock-counts" -Headers $auth -ContentType "application/json" -Body (@{ skus = @($cntSku, $cntSku2) } | ConvertTo-Json)
$cntTasks = $null
for ($i = 0; $i -lt 20; $i++) { Start-Sleep -Seconds 1; $cntTasks = @(Invoke-RestMethod -Uri "$BaseUrl/tasks?view=ALL&limit=200" -Headers $auth | ForEach-Object { $_.tasks } | Where-Object { $_.subject.type -eq "STOCK_COUNT" -and $_.subject.id -eq $cnt.countId }); if ($cntTasks.Count -ge 2) { break } }
Check "one count task per product, open at once, in the task inbox" ($cnt.status -eq "COUNTING" -and $cnt.lines.Count -eq 2 -and $cntTasks.Count -eq 2 -and @($cntTasks | Where-Object { $_.elementId -ne "UserTask_CountShelf" }).Count -eq 0)
function Send-Count($sku, $n) { for ($i = 0; $i -lt 10; $i++) { try { return Invoke-RestMethod -Method Post -Uri "$BaseUrl/stock-counts/$($cnt.countId)/lines/$sku" -Headers $auth -ContentType "application/json" -Body (@{ counted = $n } | ConvertTo-Json) } catch { Start-Sleep -Seconds 1 } } }
Send-Count $cntSku 12 | Out-Null
Send-Count $cntSku2 9 | Out-Null
$cntW = $null
for ($i = 0; $i -lt 25; $i++) { Start-Sleep -Seconds 1; $cntW = Invoke-RestMethod -Uri "$BaseUrl/stock-counts/$($cnt.countId)" -Headers $auth; if ($cntW.status -ne "COUNTING") { break } }
Check "a difference of 8 waits for a manager; counting the same shelf again is 409" ($cntW.status -eq "WAITING_APPROVAL" -and $cntW.differences -eq 2 -and (Get-StatusCode POST "$BaseUrl/stock-counts/$($cnt.countId)/lines/$cntSku" (@{ counted = 1 } | ConvertTo-Json)) -eq 409)
$cntD = $null
for ($i = 0; $i -lt 10; $i++) { try { $cntD = Invoke-RestMethod -Method Post -Uri "$BaseUrl/stock-counts/$($cnt.countId)/approval" -Headers $auth -ContentType "application/json" -Body '{"approved":true}'; break } catch { Start-Sleep -Seconds 1 } }
$cntDone = $null
for ($i = 0; $i -lt 25; $i++) { Start-Sleep -Seconds 1; $cntDone = Invoke-RestMethod -Uri "$BaseUrl/stock-counts/$($cnt.countId)" -Headers $auth; if ($cntDone.status -eq "CORRECTED") { break } }
$cntP1 = Invoke-RestMethod -Uri "$BaseUrl/inventory/$cntSku" -Headers $auth
$cntP2 = Invoke-RestMethod -Uri "$BaseUrl/inventory/$cntSku2" -Headers $auth
Check "approved: both products corrected to what was counted, by the api user" ($cntDone.status -eq "CORRECTED" -and $cntDone.decidedBy -eq "api" -and $cntP1.stock -eq 12 -and $cntP2.stock -eq 9 -and @($cntDone.lines | Where-Object { -not $_.corrected }).Count -eq 0)

Write-Host "`n81. Daily ops digest (ops-digest)"
$dgBefore = @((Invoke-RestMethod -Uri "$BaseUrl/ops/digests?limit=50" -Headers $auth).digests | ForEach-Object { $_.digestId })
$dgReq = Invoke-WebRequest -UseBasicParsing -Method Post -Uri "$BaseUrl/ops/digests" -Headers $auth
$dg = $null
for ($i = 0; $i -lt 25; $i++) { Start-Sleep -Seconds 1; $dg = (Invoke-RestMethod -Uri "$BaseUrl/ops/digests?limit=5" -Headers $auth).digests | Where-Object { $dgBefore -notcontains $_.digestId -and $_.requestedBy -eq "api" } | Select-Object -First 1; if ($dg -and $dg.sentAt) { break } }
Check "send now: 202, a requested digest is collected and sent" ($dgReq.StatusCode -eq 202 -and $dg -and $dg.trigger -eq "REQUESTED" -and $dg.sentTo -and $dg.text -like "Ops digest since *")
$dgFig = $dg.figures
Check "figures are counted and attention lines match them" ($null -ne $dgFig.ordersPlaced -and $dgFig.tasksOpen -ge 0 -and (($dgFig.openIncidents -gt 0) -eq [bool](@($dg.attention) -like "*open incident*")) -and (($dg.attention.Count -gt 0) -eq ($dg.text -like "*Needs attention:*")))
$dgMsgs = @((Invoke-RestMethod -Uri "$BaseUrl/notifications?subjectType=DIGEST&limit=200" -Headers $auth).latest | Where-Object { $_.subjectId -eq $dg.digestId })
$dgOne = Invoke-RestMethod -Uri "$BaseUrl/ops/digests/$($dg.digestId)" -Headers $auth
Check "the digest went through the outbox once, with the template the gateway chose" ($dgOne.digestId -eq $dg.digestId -and (Get-StatusCode GET "$BaseUrl/ops/digests/DIG-NOPE") -eq 404 -and ($dgMsgs.Count -eq 1 -and $dgMsgs[0].template -eq $(if ($dg.attention.Count) { "OPS_DIGEST_ATTENTION" } else { "OPS_DIGEST" })))

Write-Host "`nOrders: happy=$happy oos=$oos approval=$approval approved=$approve vip=$vip declined=$declined refund=$refund outage=$outage webhook=$webhookId inventory=$skuA,$skuB returns=$retAccept,$retReject,$retDamaged promo=$promo recall=$($recall.recallId) subscriptions=$subA,$subB giftCards=$cardPart,$cardFull,$cardDeclined backorders=$bo1,$bo2,$bo3 quotes=$skuQ,$skuQW approval-deadline=$apOrder fraud=$frNone,$frFlag,$frBlock,$frTwo four-eyes=$fe,$feNo stock-report=$($srNew.reportId) address=$ad support=$sc repairs=$rp1,$rp2,$rp3 heatmap=$hm1 shipping=$sc1 photos=$phRet bulk=$bk1,$bk2,$bk3 tasks=$tk1 rates=$rtOrder messages=$msgOrder variables=$varOrder path=$pathOrder outbox=$nbOrder find=$fdOrder incidents=$icOrder"
Write-Host "Leftovers on purpose: VIP and approved orders wait for delivery (escalates after 10 min); outage has an open incident."
if ($script:failures -gt 0) { Write-Host "`n$($script:failures) check(s) FAILED" -ForegroundColor Red; exit 1 }
Write-Host "`nAll checks passed" -ForegroundColor Green
