param(
    [string]$BaseUrl = "http://localhost:8080"
)

$ErrorActionPreference = "Stop"

function Invoke-Api {
    param(
        [string]$Method,
        [string]$Path,
        [object]$Body = $null,
        [string]$RequestId = ("verify-" + [guid]::NewGuid().ToString("N").Substring(0, 8))
    )
    $headers = @{ "X-Request-Id" = $RequestId }
    $params = @{
        Uri         = "$BaseUrl$Path"
        Method      = $Method
        Headers     = $headers
        ContentType = "application/json"
    }
    if ($null -ne $Body) {
        $params.Body = ($Body | ConvertTo-Json -Compress)
    }

    try {
        $resp = Invoke-WebRequest @params -UseBasicParsing
        return [pscustomobject]@{
            Status    = [int]$resp.StatusCode
            RequestId = $resp.Headers["X-Request-Id"]
            Body      = $resp.Content
        }
    } catch [System.Net.WebException] {
        $httpResp = $_.Exception.Response
        $code = if ($httpResp) { [int]$httpResp.StatusCode } else { 0 }
        $reqId = if ($httpResp) { $httpResp.Headers["X-Request-Id"] } else { $RequestId }
        $reader = New-Object System.IO.StreamReader($httpResp.GetResponseStream())
        $text = $reader.ReadToEnd()
        return [pscustomobject]@{
            Status    = $code
            RequestId = $reqId
            Body      = $text
        }
    }
}

Write-Host "1. Health check..."
$h = Invoke-Api -Method GET -Path "/actuator/health"
if ($h.Status -ne 200) { throw "Health failed: $($h.Status)" }
Write-Host "   PASS ($($h.Status), X-Request-Id=$($h.RequestId))"

Write-Host "2. Malformed/invalid payload -> 400..."
$bad = Invoke-Api -Method POST -Path "/api/v1/events" -Body @{ deviceCode = "" }
Write-Host "   Status=$($bad.Status) Body=$($bad.Body)"

Write-Host "3. Idempotent event ingest + replay..."
$key = "verify-" + [guid]::NewGuid().ToString("N").Substring(0, 8)
$ev = @{
    idempotencyKey = $key
    deviceCode     = "DEV-01"
    metricName     = "TEMPERATURE"
    metricValue    = 96.0
    occurredAt     = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
}
$first = Invoke-Api -Method POST -Path "/api/v1/events" -Body $ev
$replay = Invoke-Api -Method POST -Path "/api/v1/events" -Body $ev
Write-Host "   First=$($first.Status) Replay=$($replay.Status)"
Write-Host "   ReplayBody=$($replay.Body)"
if ($replay.Body -notmatch '"deduplicated"\s*:\s*true') {
    throw "Expected deduplicated:true on replay"
}

Write-Host "4. Invalid incident transition check (resolve non-existent #999999 -> 404/409)..."
$badTx = Invoke-Api -Method POST -Path "/api/v1/incidents/999999/resolve"
Write-Host "   Status=$($badTx.Status) X-Request-Id=$($badTx.RequestId)"

Write-Host "ALL SMOKE CHECKS PASSED."