<#
  Sends one order per scenario to the demo app (http://localhost:8081) and prints
  what to look for in Operate / Tasklist. For an automated pass/fail check, use verify-e2e.ps1.

  Usage (app and Camunda 8 Run must be running):
    .\scripts\run-scenarios.ps1
    .\scripts\run-scenarios.ps1 -ConfirmDelivery   # also confirms delivery for the happy path
#>
param(
  [string]$BaseUrl = "http://localhost:8081",
  [string]$WebhookUrl = "http://localhost:8086/inbound/new-order",
  [string]$User = "api",
  [string]$Password = $(if ($env:APP_API_PASSWORD) { $env:APP_API_PASSWORD } else { "api-secret" }),
  [switch]$ConfirmDelivery
)

$token = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes("${User}:${Password}"))
$auth = @{ Authorization = "Basic $token" }

function New-Order($name, $body) {
  $json = $body | ConvertTo-Json -Depth 5
  $result = Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders" -Headers $auth -ContentType "application/json" -Body $json
  [pscustomobject]@{ Scenario = $name; OrderId = $result.orderId; ProcessInstanceKey = $result.processInstanceKey }
}

$item  = @(@{ sku = "SKU-1"; quantity = 2 })
$email = "anna@example.com"

$orders = @(
  New-Order "1 Happy path (2 items)" @{ customerEmail = $email; amount = 250;  items = @(@{ sku = "SKU-1"; quantity = 2 }, @{ sku = "SKU-2"; quantity = 1 }) }
  New-Order "2 Out of stock"         @{ customerEmail = $email; amount = 100;  items = @(@{ sku = "OOS-1"; quantity = 1 }) }
  New-Order "3 Needs approval"       @{ customerEmail = $email; amount = 5000; items = $item }
  New-Order "4 VIP skips approval"   @{ customerEmail = $email; amount = 5000; customerTier = "VIP"; items = $item }
  New-Order "5 Card declined"        @{ customerEmail = $email; amount = 80;   paymentMethod = "DECLINED-CARD"; items = $item }
  New-Order "6 Shipping outage"      @{ customerEmail = $email; amount = 60;   simulateShippingOutage = $true; items = $item }
  New-Order "7 Cancel after payment" @{ customerEmail = $email; amount = 90;   items = $item }
)

$webhookBody = @{ customerEmail = $email; amount = 75; items = $item } | ConvertTo-Json -Depth 5
Invoke-RestMethod -Method Post -Uri $WebhookUrl -ContentType "application/json" -Body $webhookBody | Out-Null
$orders += [pscustomobject]@{ Scenario = "8 Started by webhook"; OrderId = "(WH-..., see GET /orders)"; ProcessInstanceKey = "" }
$orders | Format-Table -AutoSize

Start-Sleep -Seconds 5   # give the workers time to reach shipping
Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders/$($orders[6].OrderId)/cancel" -Headers $auth | Out-Null
Write-Host "Cancel sent for $($orders[6].OrderId) -> refunded and cancelled."

if ($ConfirmDelivery) {
  $happy = $orders[0].OrderId
  Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders/$happy/delivery-confirmed" -Headers $auth | Out-Null
  Write-Host "Delivery confirmed for $happy -> it should now be completed."
}

Write-Host @"

What to expect (Operate: http://localhost:8080/operate, Tasklist: http://localhost:8080/tasklist, demo/demo):
  1 Happy path        two 'Reserve stock' jobs, then waits for delivery in shipping-process (completes with -ConfirmDelivery)
  2 Out of stock      completed at 'Order cancelled (no stock)'
  3 Needs approval    AI review (or 'unavailable' without a key), then waits for 'Approve order' in Tasklist
  4 VIP skips approval waits for delivery confirmation
  5 Card declined     completed at 'Payment failed'
  6 Shipping outage   incident on 'Ship order' (shipping-process) after 3 attempts (~10 s)
  7 Cancel after payment  'Refund payment' ran (compensation), then 'Order cancelled by customer'
  8 Webhook           same as the happy path, source 'webhook'
Check any order: GET $BaseUrl/orders/<orderId> (login $User)
"@
