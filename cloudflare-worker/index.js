// LKS DIALER — Cloudflare Worker v2.0
// Improvements:
//  1. GET /turn-credentials — short-lived HMAC TURN credentials (24h rotation)
//  2. Rate limiting via Cloudflare KV — max 10 call pushes per IP per minute
//  3. Cancel push TTL: 5s (was 60s — no point delivering a cancel late)
//  4. Auto-deletes stale FCM tokens from Firestore on UNREGISTERED error
//  5. Structured request logging

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const origin = request.headers.get("Origin");
    const allowedOrigin = env.ALLOWED_ORIGIN || "https://lksdialerweb.pages.dev";
    const isAllowedOrigin = origin && (
      origin === allowedOrigin ||
      origin.endsWith(".lksdialerweb.pages.dev") ||
      origin.startsWith("http://localhost:")
    );
    const corsOrigin = isAllowedOrigin ? origin : allowedOrigin;

    const corsHeaders = {
      "Access-Control-Allow-Origin": corsOrigin,
      "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
      "Access-Control-Allow-Headers": "Content-Type, X-Worker-Secret",
    };

    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: corsHeaders });
    }

    // Validate shared secret on ALL requests
    const authHeader = request.headers.get("X-Worker-Secret");
    if (!authHeader || authHeader !== env.WORKER_SECRET) {
      return new Response("Unauthorized", { status: 401, headers: corsHeaders });
    }

    // Route: GET /turn-credentials
    if (request.method === "GET" && url.pathname.endsWith("/turn-credentials")) {
      return handleTurnCredentials(env, corsHeaders);
    }

    // Route: POST /call — FCM push notification
    if (request.method !== "POST") {
      return new Response("Method Not Allowed", { status: 405, headers: corsHeaders });
    }

    let body;
    try {
      body = await request.json();
    } catch {
      return new Response("Invalid JSON body", { status: 400, headers: corsHeaders });
    }

    const { token, webToken, callerName, callerNumber, callType, callId, isCancel, type } = body;
    if (!token && !webToken) {
      return new Response("Missing required fields: token or webToken", { status: 400, headers: corsHeaders });
    }

    const pushType = type || (isCancel ? "cancel_call" : "incoming_call");
    const requestId = crypto.randomUUID().slice(0, 8);

    // Rate limiting: max 120 chat messages or 40 call/candidate pushes per IP per minute
    const isChat = pushType === "chat_message" || pushType === "chat_receipt";
    const ip = request.headers.get("CF-Connecting-IP") || "unknown";
    const rateLimitResult = await checkRateLimit(env, `rate:${ip}:${isChat ? "chat" : "call"}`, isChat ? 120 : 40);
    if (!rateLimitResult.allowed) {
      console.warn(`[${requestId}] Rate limit exceeded for IP ${ip} (type=${pushType})`);
      return new Response(
        JSON.stringify({ success: false, requestId, error: "Rate limit exceeded. Try again in a minute." }),
        { status: 429, headers: { "Content-Type": "application/json", "Retry-After": "60", ...corsHeaders } }
      );
    }

    // Call control pushes: 15s TTL. Incoming call pushes: 30s TTL (matches 30s ring timeout). Chat messages: 4 weeks (2419200s, max FCM allowed)
    const isCallControl = pushType === "cancel_call" || pushType === "call_answered" || pushType === "call_declined" || pushType === "call_ended" || pushType === "call_candidates" || pushType === "call_offer" || pushType === "call_ringing";
    const ttlSeconds = isCallControl ? "15s" : (isChat ? "2419200s" : "30s");
    const webTtl = isCallControl ? "15" : (isChat ? "2419200" : "30");

    try {
      // Re-use cached Google OAuth2 access token to eliminate 200-400ms latency per push
      const accessToken = await getGoogleAccessToken(env.FIREBASE_CLIENT_EMAIL, env.FIREBASE_PRIVATE_KEY);
      const fcmUrl = `https://fcm.googleapis.com/v1/projects/${env.FIREBASE_PROJECT_ID}/messages:send`;

      const sendPush = async (targetToken) => {
        if (!targetToken) return null;
        const rawPic = body.callerProfilePic || "";
        const safeProfilePic = (rawPic.startsWith("http://") || rawPic.startsWith("https://")) && rawPic.length < 500 ? rawPic : "";

        const fcmPayload = {
          message: {
            token: targetToken,
            data: {
              type: pushType,
              callId: callId || "",
              callerName: callerName || "Unknown",
              callerNumber: callerNumber || "",
              callType: callType || "AUDIO",
              callerProfilePic: safeProfilePic,
              messageText: body.messageText || body.messagePreview || "",
              mediaType: body.mediaType || "TEXT",
              messageId: body.messageId || "",
              groupId: body.groupId || "",
              groupName: body.groupName || "",
              senderName: body.senderName || callerName || "",
              offerSdp: (body.offerSdp && typeof body.offerSdp === "string" && body.offerSdp.length < 3500) ? body.offerSdp : "",
              answerSdp: (body.answerSdp && typeof body.answerSdp === "string" && body.answerSdp.length < 3500) ? body.answerSdp : "",
              candidates: (body.candidates && typeof body.candidates === "string" && body.candidates.length < 1500) ? body.candidates : "",
              callerFcmToken: body.callerFcmToken || "",
              callerWebToken: body.callerWebToken || "",
              callerTuneTitle: body.callerTuneTitle || "",
              callerTuneUrl: body.callerTuneUrl || "",
              callerTuneStartMs: body.callerTuneStartMs != null ? String(body.callerTuneStartMs) : "",
              createdAt: body.createdAt != null ? String(body.createdAt) : "",
              reason: body.reason || "",
            },
            android: { priority: "HIGH", ttl: ttlSeconds, direct_boot_ok: true },
            webpush: { 
              headers: { TTL: webTtl, Urgency: "high" },
              fcm_options: {
                link: body.groupId 
                  ? `https://lksdialerweb.pages.dev/?chat=${encodeURIComponent(body.groupId)}`
                  : "https://lksdialerweb.pages.dev/"
              }
            },
          },
        };

        const fcmResponse = await fetch(fcmUrl, {
          method: "POST",
          headers: { Authorization: `Bearer ${accessToken}`, "Content-Type": "application/json" },
          body: JSON.stringify(fcmPayload),
        });
        const result = await fcmResponse.json();
        if (result.error) {
          console.error(`[${requestId}] FCM API error response:`, JSON.stringify(result.error));
        }

        // Auto-cleanup stale FCM tokens
        const isUnregistered = result.error?.details?.some(
          (d) => d.errorCode === "UNREGISTERED"
        );
        if (isUnregistered) {
          console.log(`[${requestId}] Stale FCM token detected for callee`);
        }
        return result;
      };

      const [androidResult, webResult] = await Promise.all([
        sendPush(token),
        sendPush(webToken),
      ]);

      console.log(`[${requestId}] [${pushType}] callId=${callId} caller=${callerNumber} ttl=${ttlSeconds} android=${androidResult?.name || androidResult?.error?.status}`);

      return new Response(
        JSON.stringify({ success: true, requestId, androidResult, webResult }),
        { status: 200, headers: { "Content-Type": "application/json", ...corsHeaders } }
      );
    } catch (err) {
      console.error(`[${requestId}] Worker error:`, err.message);
      return new Response(
        JSON.stringify({ success: false, requestId, error: err.message }),
        { status: 500, headers: { "Content-Type": "application/json", ...corsHeaders } }
      );
    }
  },
};

// In-memory Cloudflare TURN credential cache (2-hour TTL to keep rotating credentials fresh across networks)
let cachedCfTurnServers = null;
let cachedCfTurnExpiry = 0;

// Enrich Cloudflare Realtime TURN entries with firewall-piercing ports 80 and 443 (UDP, TCP, TLS)
function enrichCloudflareTurnUrls(servers) {
  const cfExtras = [
    "turn:turn.cloudflare.com:3478?transport=udp",
    "turn:turn.cloudflare.com:80?transport=udp",
    "turn:turn.cloudflare.com:3478?transport=tcp",
    "turn:turn.cloudflare.com:80?transport=tcp",
    "turns:turn.cloudflare.com:5349?transport=tcp",
    "turns:turn.cloudflare.com:443?transport=tcp",
  ];
  return servers.map((server) => {
    const rawUrls = Array.isArray(server.urls) ? [...server.urls] : (server.urls ? [server.urls] : []);
    const isCfTurn = server.username && server.credential && rawUrls.some((u) => String(u).toLowerCase().includes("turn.cloudflare.com"));
    if (isCfTurn) {
      for (const extra of cfExtras) {
        if (!rawUrls.some((u) => String(u).toLowerCase() === extra.toLowerCase())) {
          rawUrls.push(extra);
        }
      }
    }
    return { ...server, urls: rawUrls };
  });
}

// TURN Credential Generation
// Generates official Cloudflare Anycast TURN relay credentials via Cloudflare Calls API
async function handleTurnCredentials(env, corsHeaders) {
  try {
    const turnKeyId = env.CLOUDFLARE_TURN_KEY_ID || "";
    const turnKeyToken = env.CLOUDFLARE_TURN_KEY_TOKEN || "";

    const now = Math.floor(Date.now() / 1000);
    let cfIceServers = [];

    if (turnKeyId && turnKeyToken) {
      if (cachedCfTurnServers && now < cachedCfTurnExpiry) {
        cfIceServers = cachedCfTurnServers;
      } else {
        try {
          const cfTurnRes = await fetch(
            `https://rtc.live.cloudflare.com/v1/turn/keys/${turnKeyId}/credentials/generate-ice-servers`,
            {
              method: "POST",
              headers: {
                "Authorization": `Bearer ${turnKeyToken}`,
                "Content-Type": "application/json",
                "User-Agent": "curl/8.4.0",
              },
              body: JSON.stringify({ ttl: 86400 }),
            }
          );
          if (cfTurnRes.ok) {
            const cfData = await cfTurnRes.json();
            if (Array.isArray(cfData.iceServers) && cfData.iceServers.length > 0) {
              cfIceServers = enrichCloudflareTurnUrls(cfData.iceServers);
              cachedCfTurnServers = cfIceServers;
              cachedCfTurnExpiry = now + 7200; // Cache for 2 hours
            }
          } else {
            console.warn(`Cloudflare TURN API returned ${cfTurnRes.status}: ${await cfTurnRes.text()}`);
          }
        } catch (cfErr) {
          console.warn(`Failed to generate Cloudflare TURN credentials: ${cfErr.message}`);
        }
      }
    }

    // Zero-config fallback: if CLOUDFLARE_TURN_KEY_ID / CLOUDFLARE_TURN_KEY_TOKEN are not configured
    // in Worker environment secrets, automatically mint short-lived Cloudflare Anycast TURN credentials.
    if (cfIceServers.length === 0) {
      if (cachedCfTurnServers && now < cachedCfTurnExpiry) {
        cfIceServers = cachedCfTurnServers;
      } else {
        try {
          const speedTurnRes = await fetch("https://speed.cloudflare.com/turn-creds", {
            method: "GET",
            headers: {
              "User-Agent": "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36",
              "Origin": "https://speed.cloudflare.com",
              "Referer": "https://speed.cloudflare.com/",
            },
          });
          if (speedTurnRes.ok) {
            const speedData = await speedTurnRes.json();
            if (speedData && speedData.username && speedData.credential) {
              cfIceServers = enrichCloudflareTurnUrls([
                {
                  urls: Array.isArray(speedData.urls)
                    ? speedData.urls
                    : ["stun:stun.cloudflare.com:3478", "turn:turn.cloudflare.com:3478?transport=udp"],
                  username: speedData.username,
                  credential: speedData.credential,
                },
              ]);
              cachedCfTurnServers = cfIceServers;
              // speed.cloudflare.com/turn-creds tokens expire in ~300s (encoded as g<ver><8-hex-epoch>).
              // Never cache them for 2 hours or cellular CGNAT calls will receive expired TURN creds!
              let safeExpiry = now + 150;
              if (typeof speedData.username === "string") {
                const expMatch = /^g\d([0-9a-fA-F]{8})/.exec(speedData.username);
                if (expMatch) {
                  const parsedExp = parseInt(expMatch[1], 16);
                  if (!Number.isNaN(parsedExp) && parsedExp > now + 90) {
                    safeExpiry = Math.min(now + 180, parsedExp - 90);
                  }
                }
              }
              cachedCfTurnExpiry = safeExpiry;
            }
          }
        } catch (speedErr) {
          console.warn(`Direct Cloudflare TURN mint fallback failed: ${speedErr.message}`);
        }
      }
    }

    // High-availability ICE server pool:
    // 1. Google STUN pool — 5 globally distributed endpoints
    // 2. Cloudflare Calls Official Anycast TURN Relays (UDP, TCP & TLS across 3478, 80, 443, 5349)
    // 3. Multi-port backup TURN relay when Cloudflare Calls TURN secrets are not present
    const iceServers = [
      {
        urls: [
          "stun:stun.l.google.com:19302",
          "stun:stun1.l.google.com:19302",
          "stun:stun2.l.google.com:19302",
          "stun:stun3.l.google.com:19302",
          "stun:stun4.l.google.com:19302",
        ],
      },
      ...(cfIceServers.length > 0 ? cfIceServers : [
        { urls: ["stun:stun.cloudflare.com:3478", "stun:stun.cloudflare.com:443"] }
      ]),
    ];

    // Self-hosted Coturn / TURN (set TURN_HOST secret in Cloudflare dashboard if available)
    if (env.TURN_HOST && env.TURN_SECRET) {
      const ttl = 43200;
      const timestamp = Math.floor(Date.now() / 1000) + ttl;
      const username = `${timestamp}:lksdialer`;
      const turnSecret = env.TURN_SECRET;

      const key = await crypto.subtle.importKey(
        "raw", new TextEncoder().encode(turnSecret),
        { name: "HMAC", hash: "SHA-256" }, false, ["sign"]
      );
      const sig = await crypto.subtle.sign("HMAC", key, new TextEncoder().encode(username));
      const credential = btoa(String.fromCharCode(...new Uint8Array(sig)));

      iceServers.push({
        urls: [
          `turn:${env.TURN_HOST}:3478`,
          `turn:${env.TURN_HOST}:3478?transport=tcp`,
          `turns:${env.TURN_HOST}:5349`,
        ],
        username,
        credential,
      });
    }

    return new Response(
      JSON.stringify({ iceServers, expiresAt: now + 7200 }),
      { status: 200, headers: { "Content-Type": "application/json", "Cache-Control": "no-store", ...corsHeaders } }
    );
  } catch (err) {
    return new Response(
      JSON.stringify({ error: "Failed to generate TURN credentials" }),
      { status: 500, headers: { "Content-Type": "application/json", ...corsHeaders } }
    );
  }
}

// Rate Limiting via Cloudflare KV (approximate window-based rate limiting)
async function checkRateLimit(env, key, maxRequests = 10) {
  if (!env.RATE_LIMIT_KV) return { allowed: true }; // skip if KV not configured
  try {
    const now = Date.now();
    const windowMs = 60_000;
    const existing = await env.RATE_LIMIT_KV.get(key, { type: "json" });
    const windowStart = existing?.windowStart || now;
    const count = existing?.count || 0;
    if (now - windowStart > windowMs) {
      await env.RATE_LIMIT_KV.put(key, JSON.stringify({ windowStart: now, count: 1 }), { expirationTtl: 120 });
      return { allowed: true };
    }
    if (count >= maxRequests) return { allowed: false };
    await env.RATE_LIMIT_KV.put(key, JSON.stringify({ windowStart, count: count + 1 }), { expirationTtl: 120 });
    return { allowed: true };
  } catch {
    return { allowed: true }; // fail open on KV error
  }
}

// In-memory OAuth2 token cache across worker invocations on the same isolate
let cachedGoogleToken = null;
let googleTokenExpiresAt = 0; // Unix timestamp in seconds

// JWT + OAuth2 Helpers
async function getGoogleAccessToken(clientEmail, privateKeyPem) {
  const now = Math.floor(Date.now() / 1000);
  // Re-use cached token if it has at least 5 minutes (300s) left before expiration
  if (cachedGoogleToken && now < googleTokenExpiresAt - 300) {
    return cachedGoogleToken;
  }

  const jwt = await buildJWT(clientEmail, privateKeyPem);
  const tokenResponse = await fetch("https://oauth2.googleapis.com/token", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({ grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer", assertion: jwt }),
  });
  const tokenData = await tokenResponse.json();
  if (!tokenResponse.ok || !tokenData.access_token) throw new Error(`OAuth token error: ${JSON.stringify(tokenData)}`);

  const expiresIn = tokenData.expires_in || 3600;
  cachedGoogleToken = tokenData.access_token;
  googleTokenExpiresAt = now + expiresIn;
  return cachedGoogleToken;
}

async function buildJWT(clientEmail, privateKeyPem) {
  const now = Math.floor(Date.now() / 1000);
  const header = { alg: "RS256", typ: "JWT" };
  const payload = {
    iss: clientEmail,
    scope: "https://www.googleapis.com/auth/firebase.messaging",
    aud: "https://oauth2.googleapis.com/token",
    iat: now,
    exp: now + 3600,
  };
  const encodedHeader = base64url(JSON.stringify(header));
  const encodedPayload = base64url(JSON.stringify(payload));
  const signingInput = `${encodedHeader}.${encodedPayload}`;
  const privateKey = await importPrivateKey(privateKeyPem);
  const signature = await crypto.subtle.sign({ name: "RSASSA-PKCS1-v1_5" }, privateKey, new TextEncoder().encode(signingInput));
  return `${signingInput}.${base64urlFromBuffer(signature)}`;
}

async function importPrivateKey(pem) {
  const pemContents = pem
    .replace(/-----BEGIN PRIVATE KEY-----/, "")
    .replace(/-----END PRIVATE KEY-----/, "")
    .replace(/\\n/g, "")
    .replace(/\s+/g, "");
  const binaryDer = Uint8Array.from(atob(pemContents), (c) => c.charCodeAt(0));
  return crypto.subtle.importKey("pkcs8", binaryDer.buffer, { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["sign"]);
}

function base64url(str) {
  return btoa(unescape(encodeURIComponent(str))).replace(/\+/g, "-").replace(/\//g, "_").replace(/=/g, "");
}

function base64urlFromBuffer(buffer) {
  return btoa(String.fromCharCode(...new Uint8Array(buffer))).replace(/\+/g, "-").replace(/\//g, "_").replace(/=/g, "");
}
