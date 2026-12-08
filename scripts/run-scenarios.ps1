<#
  Sends one order per scenario to the demo app (http://localhost:8081) and prints
  what to look for in Operate / Tasklist.

  Usage (app and Camunda 8 Run must be running):
    .\scripts\run-scenarios.ps1
    .\scripts\run-scenarios.ps1 -ConfirmDelivery   # also confirms delivery for the happy path
#>
param(
  [string]$BaseUrl = "http://localhost:8081",
  [switch]$ConfirmDelivery
)

function New-Order($name, $body) {
  $json = $body | ConvertTo-Json -Depth 5
  $result = Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders" -ContentType "application/json" -Body $json
  [pscustomobject]@{
    Scenario           = $name
    OrderId            = $result.orderId
    ProcessInstanceKey = $result.processInstanceKey
  }
}

$item  = @(@{ sku = "SKU-1"; quantity = 2 })
$email = "anna@example.com"

$orders = @(
  New-Order "1 Happy path"        @{ customerEmail = $email; amount = 250;  items = $item }
  New-Order "2 Out of stock"      @{ customerEmail = $email; amount = 100;  items = @(@{ sku = "OOS-1"; quantity = 1 }) }
  New-Order "3 Needs approval"    @{ customerEmail = $email; amount = 5000; items = $item }
  New-Order "4 VIP skips approval" @{ customerEmail = $email; amount = 5000; customerTier = "VIP"; items = $item }
  New-Order "5 Card declined"     @{ customerEmail = $email; amount = 80;   paymentMethod = "DECLINED-CARD"; items = $item }
  New-Order "6 Shipping outage"   @{ customerEmail = $email; amount = 60;   simulateShippingOutage = $true; items = $item }
)
$orders | Format-Table -AutoSize

if ($ConfirmDelivery) {
  Start-Sleep -Seconds 3   # give the workers time to reach the receive task
  $happy = $orders[0].OrderId
  Invoke-RestMethod -Method Post -Uri "$BaseUrl/orders/$happy/delivery-confirmed" | Format-Table -AutoSize
  Write-Host "Delivery confirmed for $happy -> it should now be completed."
}

Write-Host @"

What to expect (Operate: http://localhost:8080/operate, Tasklist: http://localhost:8080/tasklist, demo/demo):
  1 Happy path        waits at 'Wait for delivery confirmation' (completes if -ConfirmDelivery; escalates after 10 min otherwise)
  2 Out of stock      completed at 'Order cancelled (no stock)'
  3 Needs approval    waits for 'Approve order' in Tasklist
  4 VIP skips approval waits at 'Wait for delivery confirmation'
  5 Card declined     completed at 'Order cancelled (payment)'
  6 Shipping outage   incident on 'Ship order' after 3 attempts (~10 s)
"@
