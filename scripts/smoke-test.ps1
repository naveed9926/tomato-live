param([string]$Base = "http://localhost:8080", [string]$Secret = "whsec_aiopen_r2_test")

$a = Invoke-RestMethod -Method Post -Uri "$Base/api/eval/actors" -ContentType "application/json" `
  -Body '{"riders":2,"restaurants":1,"customers":1,"near":{"lat":18.62,"lng":73.80},"rider_capacity":2}'
$cust = $a.customers[0]; $rest = $a.restaurants[0]
$hc = @{Authorization="Bearer $($cust.token)"; "Idempotency-Key"=[guid]::NewGuid().ToString()}
$hr = @{Authorization="Bearer $($rest.token)"}

$body = '{"restaurant_id":"' + $rest.id + '","items":[{"name":"Pizza","qty":2,"price":150}],"delivery":{"lat":18.63,"lng":73.81}}'
$o = Invoke-RestMethod -Method Post -Uri "$Base/api/orders" -Headers $hc -ContentType "application/json" -Body $body
"ORDER: $($o.id) status=$($o.status) total=$($o.total)"

$raw = '{"id":"evt_' + [guid]::NewGuid().ToString() + '","type":"payment.succeeded","data":{"order_id":"' + $o.id + '","amount":300}}'
$t = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
$hmac = New-Object System.Security.Cryptography.HMACSHA256
$hmac.Key = [Text.Encoding]::UTF8.GetBytes($Secret)
$sig = -join ($hmac.ComputeHash([Text.Encoding]::UTF8.GetBytes("$t.$raw")) | ForEach-Object { $_.ToString("x2") })
Invoke-RestMethod -Method Post -Uri "$Base/api/payments/webhook" -Headers @{"X-Signature"="t=$t,v1=$sig"} -ContentType "application/json" -Body $raw

foreach ($s in "ACCEPTED","READY") {
  Invoke-RestMethod -Method Post -Uri "$Base/api/orders/$($o.id)/status" -Headers $hr -ContentType "application/json" -Body "{`"status`":`"$s`"}" | Select-Object status
}

Start-Sleep 2
foreach ($r in $a.riders) {
  $h = @{Authorization="Bearer $($r.token)"}
  $off = Invoke-RestMethod -Uri "$Base/api/riders/$($r.id)/offers" -Headers $h
  "Rider $($r.id): offers=$($off.offers.Count)"
  if ($off.offers.Count -gt 0) {
    Invoke-RestMethod -Method Post -Uri "$Base/api/riders/$($r.id)/offers/$($off.offers[0].offer_id)/accept" -Headers $h | Select-Object id, status, rider_id
  }
}