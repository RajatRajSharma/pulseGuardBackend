# Verifying PulseGuard webhooks (receiver side)

Every delivery carries these headers:

| Header | Meaning |
|--------|---------|
| `X-PulseGuard-Signature` | `t=<unix seconds>,v1=<hex HMAC-SHA256>` |
| `X-PulseGuard-Timestamp` | the same unix seconds as `t=` |
| `X-PulseGuard-Event-Id`, `X-PulseGuard-Delivery-Id` | ids for logging and de-duplication |
| `X-PulseGuard-Attempt` | 1 for the first try, +1 per retry |

## How the signature is made

```
signed text = <t> + "." + <raw request body>
v1          = hex( HMAC-SHA256( endpoint secret, signed text ) )
```

## Steps on your server

1. Read the **raw body** before any JSON parsing. Parsing and re-writing can change spacing or key order, and then the signature no longer matches.
2. Read `t` and `v1` from `X-PulseGuard-Signature`.
3. Reject the request if `t` is more than 5 minutes away from your clock. This stops someone replaying a captured request later.
4. Compute the HMAC of `t + "." + rawBody` with your secret.
5. Compare with `MessageDigest.isEqual`, not `equals`. It takes the same time wherever the bytes differ, so timing does not leak the signature.
6. Retries use a new `t` and a new signature, so use `X-PulseGuard-Delivery-Id` (not the signature) to detect duplicates.

## Example (Java)

This is `SignatureVerifier` from `com.pulseguard.backend.security`:

```java
SignatureVerifier verifier = new SignatureVerifier();

boolean ok = verifier.verify(
        request.getHeader("X-PulseGuard-Signature"),
        rawBody,                      // the body exactly as received
        endpointSecret,
        Instant.now(),
        Duration.ofMinutes(5));       // timestamp tolerance

if (!ok) {
    return ResponseEntity.status(401).build();
}
```
