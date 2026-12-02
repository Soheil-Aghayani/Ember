<?php
declare(strict_types=1);

// Set this to a unique, random secret of at least 32 characters before upload.
// Keep this file private and serve it only over HTTPS.
$secret = getenv('EMBER_RELAY_SECRET') ?: 'CHANGE-THIS-TO-A-RANDOM-SECRET-BEFORE-USE';

$allowedHosts = [
    'api.accounts.firefox.com',
    'oauth.accounts.firefox.com',
    'vpn.mozilla.org',
    'firefox.settings.services.mozilla.com',
];
$requestHeaders = [
    'accept', 'authorization', 'cache-control', 'cookie', 'if-modified-since',
    'if-none-match', 'pragma', 'content-type', 'user-agent',
];
$responseHeaders = [
    'cache-control', 'content-type', 'date', 'etag', 'last-modified', 'location',
    'retry-after', 'set-cookie', 'www-authenticate', 'x-quota-limit',
    'x-quota-remaining', 'x-quota-reset',
];
$maxRequestEnvelopeBytes = 2097152;
$maxRequestBodyBytes = 1048576;
$maxResponseBytes = 16777216;

function respond(array $value, int $status = 200)
{
    http_response_code($status);
    header('Content-Type: application/json; charset=utf-8');
    header('Cache-Control: no-store');
    echo json_encode($value, JSON_UNESCAPED_SLASHES | JSON_INVALID_UTF8_SUBSTITUTE);
    exit;
}

function requestHeader(string $name): string
{
    foreach (function_exists('getallheaders') ? getallheaders() : [] as $key => $value) {
        if (strcasecmp((string)$key, $name) === 0) return (string)$value;
    }
    $serverName = 'HTTP_' . strtoupper(str_replace('-', '_', $name));
    return (string)($_SERVER[$serverName] ?? '');
}

if (strlen($secret) < 32 || strpos($secret, 'CHANGE-THIS-') === 0) {
    respond(['error' => 'relay secret is not configured'], 503);
}
if (!hash_equals($secret, requestHeader('X-Ember-Relay-Key'))) {
    respond(['error' => 'unauthorized'], 403);
}
if (($_SERVER['REQUEST_METHOD'] ?? '') === 'GET' && ($_GET['health'] ?? '') === '1') {
    respond(['relay' => 'ember-firefox-api', 'version' => 1, 'ready' => true]);
}
if (($_SERVER['REQUEST_METHOD'] ?? '') !== 'POST') {
    respond(['error' => 'method not allowed'], 405);
}
$contentLength = (int)($_SERVER['CONTENT_LENGTH'] ?? 0);
if ($contentLength > $maxRequestEnvelopeBytes) respond(['error' => 'request too large'], 413);
$raw = file_get_contents('php://input', false, null, 0, $maxRequestEnvelopeBytes + 1);
if (!is_string($raw) || strlen($raw) > $maxRequestEnvelopeBytes) respond(['error' => 'request too large'], 413);
$input = json_decode($raw, true);
if (!is_array($input)) respond(['error' => 'invalid request'], 400);

$targetRaw = $input['target'] ?? '';
$target = is_string($targetRaw) ? parse_url($targetRaw) : false;
if (
    !is_array($target) ||
    ($target['scheme'] ?? '') !== 'https' ||
    empty($target['host']) ||
    isset($target['user']) ||
    isset($target['pass']) ||
    (isset($target['port']) && (int)$target['port'] !== 443) ||
    !in_array(strtolower((string)$target['host']), $allowedHosts, true)
) {
    respond(['error' => 'target is not allowed'], 400);
}
$method = strtoupper((string)($input['method'] ?? ''));
if (!in_array($method, ['GET', 'HEAD', 'POST'], true)) respond(['error' => 'method not allowed'], 405);
$bodyBase64 = (string)($input['bodyBase64'] ?? '');
$requestBody = base64_decode($bodyBase64, true);
if ($requestBody === false || strlen($requestBody) > $maxRequestBodyBytes) respond(['error' => 'invalid request body'], 400);

$headers = [];
foreach (is_array($input['headers'] ?? null) ? $input['headers'] : [] as $header) {
    if (!is_array($header)) continue;
    $name = strtolower((string)($header['name'] ?? ''));
    $value = (string)($header['value'] ?? '');
    if (in_array($name, $requestHeaders, true) && strlen($value) <= 16_384 && strpos($value, "\r") === false && strpos($value, "\n") === false) {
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
    CURLOPT_WRITEFUNCTION => static function ($handle, string $chunk) use (&$responseBody, $maxResponseBytes): int {
        if (strlen($responseBody) + strlen($chunk) > $maxResponseBytes) return 0;
        $responseBody .= $chunk;
        return strlen($chunk);
    },
]);
if ($method !== 'GET' && $method !== 'HEAD' && $requestBody !== '') {
    curl_setopt($curl, CURLOPT_POSTFIELDS, $requestBody);
}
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
