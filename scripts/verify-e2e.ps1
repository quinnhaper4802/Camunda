<#
  End-to-end check of every scenario against a running stack (Camunda 8 Run + this app).
  Each scenario is asserted; the script prints PASS/FAIL per check and exits 1 on any failure.
  It only creates new orders: it never deletes or changes existing data.

  Usage (from the project folder; Camunda 8 Run and the app must be running):
    .\scripts\verify-e2e.ps1
    .\scripts\verify-e2e.ps1 -Password my-api-password

  Takes about 2 minutes (the AI review retries and the shipping outage retries use backoffs).
#>
param(
  [string]$BaseUrl = "http://localhost:8081",
  [string]$WebhookUrl = "http://localhost:8086/inbound/new-order",
  [string]$User = "api",
  [string]$Password = $(if ($env:APP_API_PASSWORD) { $env:APP_API_PASSWORD } else { "api-secret" }),
  [int]$TimeoutSeconds = 60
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
$email = "anna@example.com"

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
$vip      = New-Order @{ customerEmail = $email; amount = 5000; customerTier = "VIP"; items = $item }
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

Write-Host "`nOrders: happy=$happy oos=$oos approval=$approval approved=$approve vip=$vip declined=$declined refund=$refund outage=$outage webhook=$webhookId inventory=$skuA,$skuB"
Write-Host "Leftovers on purpose: VIP and approved orders wait for delivery (escalates after 10 min); outage has an open incident."
if ($script:failures -gt 0) { Write-Host "`n$($script:failures) check(s) FAILED" -ForegroundColor Red; exit 1 }
Write-Host "`nAll checks passed" -ForegroundColor Green
