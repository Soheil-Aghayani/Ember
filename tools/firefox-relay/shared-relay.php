<?php
declare(strict_types=1);

// Public Guardian relay: only the token, status, and activation calls are accepted.
// Deploy only on an HTTPS host whose outbound network can reach vpn.mozilla.org.
$allowedPaths = [
    '/api/v1/fpn/token' => ['GET'],
    '/api/v1/fpn/status' => ['GET'],
    '/api/v1/fpn/activate' => ['POST'],
];
$requestHeaders = [
    'accept', 'authorization', 'cache-control', 'content-type',
    'if-modified-since', 'if-none-match', 'pragma', 'user-agent',
];
$responseHeaders = [
    'cache-control', 'content-type', 'date', 'etag', 'last-modified',
    'retry-after', 'www-authenticate', 'x-quota-limit',
    'x-quota-remaining', 'x-quota-reset',
];
$maxEnvelopeBytes = 1500000;
$maxRequestBodyBytes = 1048576;
$maxResponseBodyBytes = 16777216;

function respond(array $value, int $status = 200): void
{
    http_response_code($status);
    header('Content-Type: application/json; charset=utf-8');
    header('Cache-Control: no-store');
    echo json_encode($value, JSON_UNESCAPED_SLASHES | JSON_INVALID_UTF8_SUBSTITUTE);
    exit;
}

function createRateKey(string $path): ?string
{
    $key = @file_get_contents($path);
    if (is_string($key) && strlen($key) === 32) return $key;
    $candidate = random_bytes(32);
    $handle = @fopen($path, 'x');
    if ($handle !== false) {
        fwrite($handle, $candidate);
        fclose($handle);
        @chmod($path, 0600);
        return $candidate;
    }
    $key = @file_get_contents($path);
    return is_string($key) && strlen($key) === 32 ? $key : null;
}

function enforceRateLimit(): void
{
    $stateDir = rtrim(sys_get_temp_dir(), DIRECTORY_SEPARATOR);
    $base = $stateDir . DIRECTORY_SEPARATOR . 'ember-firefox-relay-' . hash('sha256', __FILE__);
    $key = createRateKey($base . '.key');
    $handle = @fopen($base . '.json', 'c+');
    if ($key === null || $handle === false) respond(['error' => 'rate limiter unavailable'], 503);

    if (!flock($handle, LOCK_EX)) {
        fclose($handle);
        respond(['error' => 'rate limiter unavailable'], 503);
    }
    $raw = stream_get_contents($handle);
    $state = is_string($raw) ? json_decode($raw, true) : null;
    if (!is_array($state)) $state = [];

    $remote = (string)($_SERVER['REMOTE_ADDR'] ?? 'unknown');
    $client = hash_hmac('sha256', $remote, $key);
    $now = time();
    $window = intdiv($now, 60);
    $entry = $state[$client] ?? [];
    if (($entry['window'] ?? -1) !== $window) {
        $entry = ['window' => $window, 'count' => 0];
    }
    $entry['count'] = (int)$entry['count'] + 1;
    $state[$client] = $entry;
    foreach ($state as $identity => $row) {
        if (!is_array($row) || (int)($row['window'] ?? 0) < $window - 1) unset($state[$identity]);
    }

    rewind($handle);
    ftruncate($handle, 0);
    fwrite($handle, json_encode($state, JSON_UNESCAPED_SLASHES));
    fflush($handle);
    @chmod($base . '.json', 0600);
    flock($handle, LOCK_UN);
    fclose($handle);

    if ($entry['count'] > 120) respond(['error' => 'rate limit exceeded'], 429);
}

if (($_SERVER['REQUEST_METHOD'] ?? '') === 'GET' && ($_GET['health'] ?? '') === '1') {
    respond(['relay' => 'ember-firefox-api', 'version' => 1, 'ready' => true]);
}
if (($_SERVER['REQUEST_METHOD'] ?? '') !== 'POST') respond(['error' => 'method not allowed'], 405);

$length = (int)($_SERVER['CONTENT_LENGTH'] ?? 0);
if ($length > $maxEnvelopeBytes) respond(['error' => 'request too large'], 413);
$raw = file_get_contents('php://input', false, null, 0, $maxEnvelopeBytes + 1);
if (!is_string($raw) || strlen($raw) > $maxEnvelopeBytes) respond(['error' => 'request too large'], 413);
$input = json_decode($raw, true);
if (!is_array($input)) respond(['error' => 'invalid request'], 400);

$targetRaw = $input['target'] ?? '';
$target = is_string($targetRaw) ? parse_url($targetRaw) : false;
if (
    !is_array($target) ||
    ($target['scheme'] ?? '') !== 'https' ||
    strtolower((string)($target['host'] ?? '')) !== 'vpn.mozilla.org' ||
    isset($target['user']) || isset($target['pass']) || isset($target['fragment']) ||
    isset($target['query']) ||
    (isset($target['port']) && (int)$target['port'] !== 443)
) {
    respond(['error' => 'target is not allowed'], 400);
}
$path = (string)($target['path'] ?? '/');
$method = strtoupper((string)($input['method'] ?? ''));
if (!isset($allowedPaths[$path]) || !in_array($method, $allowedPaths[$path], true)) {
    respond(['error' => 'target or method is not allowed'], 403);
}

$bodyBase64 = (string)($input['bodyBase64'] ?? '');
$requestBody = base64_decode($bodyBase64, true);
if ($requestBody === false || strlen($requestBody) > $maxRequestBodyBytes) {
    respond(['error' => 'invalid request body'], 400);
}
if ($method === 'GET' && $requestBody !== '') respond(['error' => 'GET body is not allowed'], 400);

enforceRateLimit();

$headers = [];
foreach (is_array($input['headers'] ?? null) ? $input['headers'] : [] as $header) {
    if (!is_array($header)) continue;
    $name = strtolower((string)($header['name'] ?? ''));
    $value = (string)($header['value'] ?? '');
    if (
        in_array($name, $requestHeaders, true) && strlen($value) <= 16_384 &&
        strpos($value, "\r") === false && strpos($value, "\n") === false
    ) {
        $headers[] = $name . ': ' . $value;
    }
}

$receivedHeaders = [];
$responseBody = '';
$curl = curl_init((string)$targetRaw);
if ($curl === false) respond(['error' => 'could not start request'], 502);
curl_setopt_array($curl, [
    CURLOPT_CUSTOMREQUEST => $method,
    CURLOPT_RETURNTRANSFER => false,
    CURLOPT_FOLLOWLOCATION => false,
    CURLOPT_MAXREDIRS => 0,
    CURLOPT_CONNECTTIMEOUT => 15,
    CURLOPT_TIMEOUT => 45,
    CURLOPT_SSL_VERIFYPEER => true,
    CURLOPT_SSL_VERIFYHOST => 2,
    CURLOPT_PROTOCOLS => CURLPROTO_HTTPS,
    CURLOPT_HTTPHEADER => $headers,
    CURLOPT_HEADERFUNCTION => static function ($handle, string $line) use (&$receivedHeaders, $responseHeaders): int {
        $length = strlen($line);
        $separator = strpos($line, ':');
        if ($separator !== false) {
            $name = strtolower(trim(substr($line, 0, $separator)));
            $value = trim(substr($line, $separator + 1));
            if (in_array($name, $responseHeaders, true)) $receivedHeaders[] = ['name' => $name, 'value' => $value];
        }
        return $length;
    },
    CURLOPT_WRITEFUNCTION => static function ($handle, string $chunk) use (&$responseBody, $maxResponseBodyBytes): int {
        if (strlen($responseBody) + strlen($chunk) > $maxResponseBodyBytes) return 0;
        $responseBody .= $chunk;
        return strlen($chunk);
    },
]);
if ($method !== 'GET' && $requestBody !== '') curl_setopt($curl, CURLOPT_POSTFIELDS, $requestBody);
$ok = curl_exec($curl);
$status = (int)curl_getinfo($curl, CURLINFO_RESPONSE_CODE);
curl_close($curl);
if ($ok === false || $status < 100 || $status > 599) respond(['error' => 'upstream request failed'], 502);

respond([
    'status' => $status,
    'message' => '',
    'headers' => $receivedHeaders,
    'bodyBase64' => base64_encode($responseBody),
]);
