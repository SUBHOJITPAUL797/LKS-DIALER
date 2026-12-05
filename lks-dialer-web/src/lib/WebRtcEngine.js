import { db, messaging } from './firebase';
import { getToken } from 'firebase/messaging';
import { 
  collection, doc, setDoc, getDoc, updateDoc, onSnapshot, 
  query, where, getDocs, addDoc, serverTimestamp, arrayUnion 
} from 'firebase/firestore';
import { callSounds } from './CallSounds';
import { formatAvatarUrl } from './ImageUtils';
import { chatCryptoWeb } from './ChatCryptoWeb';
import { numbersMatch } from './ChatRepositoryWeb';

const BACKUP_TURN_SERVER = {
  urls: [
    'turn:a.relay.metered.ca:80',
    'turn:a.relay.metered.ca:80?transport=tcp',
    'turn:a.relay.metered.ca:443',
    'turn:a.relay.metered.ca:443?transport=tcp',
    'turns:a.relay.metered.ca:443?transport=tcp',
    'turn:openrelay.metered.ca:80',
    'turn:openrelay.metered.ca:80?transport=tcp',
    'turn:openrelay.metered.ca:443',
    'turn:openrelay.metered.ca:443?transport=tcp',
    'turns:openrelay.metered.ca:443?transport=tcp'
  ],
  username: 'openrelayproject',
  credential: 'openrelayproject'
};

const servers = {
  iceServers: [
    { urls: ['stun:stun.l.google.com:19302'] },
    { urls: ['stun:stun.cloudflare.com:3478'] },
    BACKUP_TURN_SERVER
  ],
  iceCandidatePoolSize: 5,
};

export const PRESENCE_TIMEOUT_MS = 40000; // 40s timeout for presence staleness (matches Android)

/**
 * Checks if a user is truly online:
 * Must have isOnline == true AND lastSeen within the last 40 seconds.
 */
export function isUserOnline(user, currentMs = Date.now()) {
  if (!user) return false;
  const isOnline = user.isOnline === true || user.online === true;
  if (!isOnline) return false;
  const lastSeen = user.lastSeen?.toMillis 
    ? user.lastSeen.toMillis() 
    : (user.lastSeen?.seconds ? user.lastSeen.seconds * 1000 : Number(user.lastSeen));
  if (!lastSeen || isNaN(lastSeen) || lastSeen <= 0) return false;
  return (currentMs - lastSeen) < PRESENCE_TIMEOUT_MS;
}

/**
 * Formats lastSeen timestamp into human-readable WhatsApp-style label:
 * e.g. "last seen just now", "last seen 1m ago", "last seen today at 11:42 AM", "last seen yesterday at 3:15 PM"
 */
export function formatLastSeen(lastSeenMs, currentMs = Date.now()) {
  if (!lastSeenMs) return '';
  const ms = lastSeenMs?.toMillis 
    ? lastSeenMs.toMillis() 
    : (lastSeenMs?.seconds ? lastSeenMs.seconds * 1000 : Number(lastSeenMs));
  if (isNaN(ms) || ms <= 0) return '';
  const diff = currentMs - ms;
  if (diff < 0 || diff < 60000) return 'last seen just now';
  if (diff < 120000) return 'last seen 1m ago';
  if (diff < 3600000) return `last seen ${Math.floor(diff / 60000)}m ago`;

  const seenDate = new Date(ms);
  const nowDate = new Date(currentMs);
  
  const timeStr = seenDate.toLocaleTimeString([], { hour: 'numeric', minute: '2-digit', hour12: true });

  const isToday = seenDate.toDateString() === nowDate.toDateString();
  if (isToday) {
    return `last seen today at ${timeStr}`;
  }

  const yesterday = new Date(nowDate);
  yesterday.setDate(nowDate.getDate() - 1);
  const isYesterday = seenDate.toDateString() === yesterday.toDateString();
  if (isYesterday) {
    return `last seen yesterday at ${timeStr}`;
  }

  const dateStr = seenDate.toLocaleDateString([], { month: 'short', day: 'numeric' });
  return `last seen ${dateStr} at ${timeStr}`;
}

class WebRtcEngine {
  constructor() {
    this.peerConnection = null;
    this.localStream = null;
    this.remoteStream = new MediaStream();
    this.activeCallId = null;
    this.currentUser = null;
    this.isFrontCamera = true;
    this.iceServers = servers;
    this.activeCallPollingInterval = null;
    
    // Presence & heartbeat properties
    this.presenceInterval = null;
    this.presenceGraceTimer = null;
    this.boundVisibilityHandler = null;
    this.boundUnloadHandler = null;
    
    // Callbacks for UI updates
    this.onCallStateChange = null;
    this.onLocalStream = null;
    this.onRemoteStream = null;
    
    this.callUnsubscribers = [];
    this.fetchIceServers();

    if (typeof window !== 'undefined' && 'serviceWorker' in navigator) {
      navigator.serviceWorker.addEventListener('message', async (event) => {
        const msg = event.data;
        if (!msg) return;
        if (msg.type === 'CALL_ANSWERED') {
          console.log("⚡ CALL_ANSWERED message received from ServiceWorker for call:", msg.callId);
          callSounds.stopRingbackTone();
          this.callStatus = 'ANSWERED';
          if (msg.answerSdp && this.peerConnection && !this.hasProcessedAnswer) {
            try {
              this.hasProcessedAnswer = true;
              this.lastProcessedAnswerSdp = msg.answerSdp;
              await this.peerConnection.setRemoteDescription(new RTCSessionDescription({ type: 'answer', sdp: msg.answerSdp }));
            } catch (e) {
              console.warn("SW answerSdp setRemoteDescription error:", e);
            }
          }
          if (msg.candidates) {
            this.ingestCompactCandidates(String(msg.candidates).split(';;;').filter(Boolean));
          }
          if (this.remoteStream) {
            this.remoteStream.getAudioTracks().forEach(t => { t.enabled = true; });
          }
          if (this.onCallStateChange) {
            this.onCallStateChange({ id: msg.callId, status: 'ANSWERED', connectionStatusText: '' });
          }
        } else if (msg.type === 'CALL_CANDIDATES' && msg.candidates) {
          if (!this.activeCallId || msg.callId === this.activeCallId) {
            this.ingestCompactCandidates(String(msg.candidates).split(';;;').filter(Boolean));
          }
        } else if (msg.type === 'CALL_RINGING' && msg.callId === this.activeCallId && this.callStatus === 'CALLING') {
          this.callStatus = 'RINGING';
          callSounds.onCallRinging(null, msg.callerTuneUrl || '', Number(msg.callerTuneStartMs || 0));
          if (this.onCallStateChange) {
            this.onCallStateChange({ id: msg.callId, status: 'RINGING', connectionStatusText: 'Ringing...' });
          }
        }
      });
    }
  }

  async fetchIceServers() {
    const cfExtras = [
      "turn:turn.cloudflare.com:3478?transport=udp",
      "turn:turn.cloudflare.com:3478?transport=tcp",
      "turns:turn.cloudflare.com:443?transport=tcp"
    ];
    try {
      const res = await fetch("https://lks-dialer-call-notifier.subhojit.workers.dev/turn-credentials", {
        headers: { "X-Worker-Secret": "LKS_DIALER_EsA2u7uNJMiE0ZhbtRUnzs7tkZPe4WvJ" }
      });
      if (res.ok) {
        const data = await res.json();
        if (data.iceServers && data.iceServers.length > 0) {
          const enriched = data.iceServers
            .filter(s => String(s.username || "").toLowerCase() !== "openrelayproject")
            .map(s => {
              const rawUrls = Array.isArray(s.urls) ? [...s.urls] : (s.urls ? [s.urls] : []);
              if (s.username && s.credential && rawUrls.some(u => String(u).toLowerCase().includes("turn.cloudflare.com"))) {
                const nonCf = rawUrls.filter(u => !String(u).toLowerCase().includes("turn.cloudflare.com"));
                return { ...s, urls: [...nonCf, ...cfExtras] };
              }
              return { ...s, urls: rawUrls };
            });
          const hasCfTurn = enriched.some(s =>
            s.username && s.credential && Array.isArray(s.urls) &&
            s.urls.some(u => String(u).toLowerCase().includes("turn.cloudflare.com"))
          );
          if (hasCfTurn) {
            this.iceServers = { iceServers: enriched, iceCandidatePoolSize: 5 };
            console.log("✅ Web dynamic Cloudflare TURN servers loaded from Worker:", enriched.length);
            return;
          }
        }
      }
    } catch (e) {
      console.warn("Worker TURN fetch failed, trying direct Cloudflare Anycast TURN minting:", e);
    }

    try {
      const cfRes = await fetch("https://speed.cloudflare.com/turn-creds");
      if (cfRes.ok) {
        const cfData = await cfRes.json();
        if (cfData && cfData.username && cfData.credential) {
          this.iceServers = {
            iceServers: [
              { urls: ["stun:stun.l.google.com:19302"] },
              { urls: ["stun:stun.cloudflare.com:3478"] },
              {
                urls: cfExtras,
                username: cfData.username,
                credential: cfData.credential
              }
            ],
            iceCandidatePoolSize: 5
          };
          console.log("⚡ Web auto-minted live Cloudflare Anycast TURN credentials");
        }
      }
    } catch (e) {
      console.warn("Direct Cloudflare TURN mint fallback failed:", e);
    }
  }

  setCurrentUser(user) {
    if (user) {
      if (!user.blockedNumbers) user.blockedNumbers = [];
    }
    this.currentUser = user;
    this.syncPublicKey();
    if (user && user.phoneNumber) {
      this.startPresenceHeartbeat();
    }
  }

  /**
   * Updates user's online presence and lastSeen timestamp in Firestore.
   */
  async updateUserPresence(isOnline) {
    if (!this.currentUser || !this.currentUser.phoneNumber) return;
    const phone = this.currentUser.phoneNumber;
    const now = Date.now();
    const payload = {
      phoneNumber: phone,
      isOnline: Boolean(isOnline),
      online: Boolean(isOnline),
      lastSeen: now
    };
    try {
      const userRef = doc(db, 'users', phone);
      await setDoc(userRef, payload, { merge: true });
    } catch (e) {
      console.warn('Failed to update presence:', e);
    }
  }

  /**
   * Starts periodic presence heartbeat while user is active on the site.
   * Heartbeat sends every 20 seconds.
   * On visibility hidden, waits 10s grace before marking offline.
   * On page unload, marks offline immediately.
   */
  startPresenceHeartbeat() {
    this.stopPresenceHeartbeat(false);
    if (!this.currentUser || !this.currentUser.phoneNumber) return;

    // Mark online immediately
    this.updateUserPresence(true);

    // Periodic heartbeat every 20 seconds
    this.presenceInterval = setInterval(() => {
      if (typeof document !== 'undefined' && !document.hidden) {
        this.updateUserPresence(true);
      }
    }, 20000);

    // Handle tab visibility change
    if (typeof document !== 'undefined') {
      this.boundVisibilityHandler = () => {
        if (document.visibilityState === 'visible') {
          if (this.presenceGraceTimer) {
            clearTimeout(this.presenceGraceTimer);
            this.presenceGraceTimer = null;
          }
          this.updateUserPresence(true);
        } else {
          // Grace period to prevent flicker on rapid tab switching
          this.presenceGraceTimer = setTimeout(() => {
            this.updateUserPresence(false);
          }, 10000);
        }
      };
      document.addEventListener('visibilitychange', this.boundVisibilityHandler);
    }

    // Handle tab close / refresh
    if (typeof window !== 'undefined') {
      this.boundUnloadHandler = () => {
        this.updateUserPresence(false);
      };
      window.addEventListener('beforeunload', this.boundUnloadHandler);
      window.addEventListener('pagehide', this.boundUnloadHandler);
    }
  }

  /**
   * Stops presence heartbeat and cleans up listeners.
   */
  stopPresenceHeartbeat(markOffline = true) {
    if (this.presenceInterval) {
      clearInterval(this.presenceInterval);
      this.presenceInterval = null;
    }
    if (this.presenceGraceTimer) {
      clearTimeout(this.presenceGraceTimer);
      this.presenceGraceTimer = null;
    }
    if (this.boundVisibilityHandler && typeof document !== 'undefined') {
      document.removeEventListener('visibilitychange', this.boundVisibilityHandler);
      this.boundVisibilityHandler = null;
    }
    if (this.boundUnloadHandler && typeof window !== 'undefined') {
      window.removeEventListener('beforeunload', this.boundUnloadHandler);
      window.removeEventListener('pagehide', this.boundUnloadHandler);
      this.boundUnloadHandler = null;
    }
    if (markOffline) {
      this.updateUserPresence(false);
    }
  }

  async syncPublicKey() {
    if (!this.currentUser || !this.currentUser.phoneNumber) return;
    try {
      const pubKey = await chatCryptoWeb.getMyPublicKeyBase64();
      if (pubKey) {
        const phone = this.currentUser.phoneNumber;
        const cleanPhone = phone.replace(/[^0-9]/g, '');
        await setDoc(doc(db, 'users', phone), { publicKey: pubKey }, { merge: true });
        if (cleanPhone && cleanPhone !== phone) {
          await setDoc(doc(db, 'users', cleanPhone), { publicKey: pubKey }, { merge: true });
        }
        this.currentUser.publicKey = pubKey;
        localStorage.setItem('lksDialerUser', JSON.stringify(this.currentUser));
        console.log("Synced E2EE public key to Firestore for:", this.currentUser.phoneNumber);
      }
    } catch (e) {
      console.warn('Failed to sync public key:', e);
    }
  }

  async setupLocalStream(callType = 'AUDIO') {
    if (this.localStream) {
      this.localStream.getTracks().forEach(t => t.stop());
    }

    this.hasNoMicrophone = false;
    this.hasNoCamera = false;

    // Check available input devices if enumerateDevices is supported
    let availableDevices = [];
    if (navigator.mediaDevices && navigator.mediaDevices.enumerateDevices) {
      try {
        availableDevices = await navigator.mediaDevices.enumerateDevices();
      } catch (err) {
        console.warn("Could not enumerate media devices:", err);
      }
    }

    const hasAudioInput = availableDevices.some(d => d.kind === 'audioinput');
    const hasVideoInput = availableDevices.some(d => d.kind === 'videoinput');

    // If VIDEO call was requested, check if a camera is actually plugged into the PC
    let wantVideo = callType === 'VIDEO';
    if (wantVideo && availableDevices.length > 0 && !hasVideoInput) {
      console.warn("User requested VIDEO call, but no videoinput camera was found on this system. Falling back to AUDIO call.");
      wantVideo = false;
      this.hasNoCamera = true;
    }

    const audioConstraints = {
      echoCancellation: { ideal: true },
      noiseSuppression: { ideal: true },
      autoGainControl: { ideal: true },
      channelCount: { ideal: 1 },
      sampleRate: { ideal: 48000 },
      sampleSize: { ideal: 16 }
    };

    let stream = null;

    if (wantVideo) {
      // Try facingMode first; if that fails (desktop webcams often don't support facingMode constraint), retry with video: true
      try {
        stream = await navigator.mediaDevices.getUserMedia({
          audio: audioConstraints,
          video: { facingMode: this.isFrontCamera ? 'user' : 'environment' }
        });
      } catch (err1) {
        console.warn("getUserMedia with facingMode failed, retrying with simple video: true", err1);
        try {
          stream = await navigator.mediaDevices.getUserMedia({
            audio: audioConstraints,
            video: true
          });
        } catch (err2) {
          console.warn("getUserMedia with video: true failed, falling back to audio only", err2);
          wantVideo = false;
          this.hasNoCamera = true;
        }
      }
    }

    // Audio-only or if video failed back to audio
    if (!stream) {
      try {
        stream = await navigator.mediaDevices.getUserMedia({ audio: audioConstraints });
      } catch (errAudio) {
        console.warn("getUserMedia with audioConstraints failed, retrying with basic audio: true", errAudio);
        try {
          stream = await navigator.mediaDevices.getUserMedia({ audio: true });
        } catch (errBasicAudio) {
          console.warn("getUserMedia with basic audio: true failed:", errBasicAudio);

          const isNotFoundError = 
            errBasicAudio.name === 'NotFoundError' || 
            errBasicAudio.name === 'DevicesNotFoundError' ||
            (errBasicAudio.message && errBasicAudio.message.toLowerCase().includes('device not found'));

          if (isNotFoundError) {
            // No physical microphone hardware is plugged into this computer!
            // Create a silent audio track using Web Audio API so the user can still connect and LISTEN to the call!
            console.warn("No physical microphone found on this device. Initializing Listen-Only silent audio track.");
            this.hasNoMicrophone = true;

            try {
              const AudioContextClass = window.AudioContext || window.webkitAudioContext;
              if (AudioContextClass) {
                const ctx = new AudioContextClass();
                const oscillator = ctx.createOscillator();
                const dst = ctx.createMediaStreamDestination();
                oscillator.connect(dst);
                oscillator.start();
                const dummyTrack = dst.stream.getAudioTracks()[0];
                if (dummyTrack) {
                  dummyTrack.enabled = false;
                  stream = new MediaStream([dummyTrack]);
                }
              }
            } catch (dummyErr) {
              console.error("Failed to create dummy audio track:", dummyErr);
            }

            if (!stream) {
              const friendlyError = new Error(
                "No microphone was found on your computer.\n\nPlease plug in a microphone, headset, or earphones to make calls."
              );
              friendlyError.name = "NotFoundError";
              throw friendlyError;
            }
          } else if (errBasicAudio.name === 'NotAllowedError' || errBasicAudio.name === 'PermissionDeniedError') {
            const friendlyError = new Error(
              "Microphone permission is blocked in your browser.\n\nPlease click the lock or site settings icon in your browser address bar and allow Microphone access."
            );
            friendlyError.name = "NotAllowedError";
            throw friendlyError;
          } else {
            throw errBasicAudio;
          }
        }
      }
    }

    this.localStream = stream;
    if (this.onLocalStream) this.onLocalStream(this.localStream);
    return this.localStream;
  }

  createPeerConnection(isCaller = false) {
    this.peerConnection = new RTCPeerConnection(this.iceServers || servers);
    
    this.remoteStream = new MediaStream();
    if (this.onRemoteStream) this.onRemoteStream(this.remoteStream);

    this.localStream?.getTracks().forEach((track) => {
      this.peerConnection.addTrack(track, this.localStream);
    });
    this.configureAudioSenderForHdVoice();

    this.peerConnection.ontrack = (event) => {
      const allowAudioNow = this.callStatus === 'ANSWERED';
      if (event.streams && event.streams[0]) {
        event.streams[0].getTracks().forEach((track) => {
          track.enabled = track.kind !== 'audio' || allowAudioNow;
          if (!this.remoteStream.getTracks().some(t => t.id === track.id)) {
            this.remoteStream.addTrack(track);
          }
        });
      } else if (event.track) {
        event.track.enabled = event.track.kind !== 'audio' || allowAudioNow;
        if (!this.remoteStream.getTracks().some(t => t.id === event.track.id)) {
          this.remoteStream.addTrack(event.track);
        }
      }
      if (this.onRemoteStream) {
        this.onRemoteStream(this.remoteStream);
      }
    };

    this.peerConnection.oniceconnectionstatechange = async () => {
      if (!this.peerConnection) return;
      const iceState = this.peerConnection.iceConnectionState;
      if (iceState === 'disconnected' || iceState === 'failed') {
        if (this.onCallStateChange) this.onCallStateChange({ id: this.activeCallId, connectionStatusText: "Reconnecting..." });
        if (this.activeCallId) {
          if (isCaller) {
            await this.triggerCallerIceRestart(this.activeCallId);
          } else {
            try {
              await updateDoc(doc(db, 'calls', this.activeCallId), {
                iceRestartRequested: Date.now()
              });
            } catch (e) {
              console.warn("Callee ICE restart request failed:", e);
            }
          }
        }
      } else if (iceState === 'connected' || iceState === 'completed') {
        this.startQualityMonitor(isCaller);
        if (this.onCallStateChange) this.onCallStateChange({ id: this.activeCallId, status: "ANSWERED", connectionStatusText: "" });
      }
    };
  }

  configureAudioSenderForHdVoice(networkBars = 4) {
    try {
      const senders = this.peerConnection?.getSenders?.() || [];
      const audioSender = senders.find(s => s.track && s.track.kind === 'audio');
      if (!audioSender || typeof audioSender.getParameters !== 'function') return;
      const params = audioSender.getParameters();
      if (params && Array.isArray(params.encodings) && params.encodings.length > 0) {
        const targetBitrate = networkBars >= 4 ? 64000 : (networkBars === 3 ? 48000 : (networkBars === 2 ? 32000 : 22000));
        if (params.encodings[0].maxBitrate !== targetBitrate) {
          params.encodings[0].maxBitrate = targetBitrate;
          audioSender.setParameters(params).catch(() => {});
        }
      }
    } catch (_) {}
  }

  startQualityMonitor(isCaller = true) {
    if (this.qualityMonitorInterval) {
      clearInterval(this.qualityMonitorInterval);
      this.qualityMonitorInterval = null;
    }
    this.prevInboundPacketsReceived = 0;
    this.prevInboundPacketsLost = 0;
    this.prevInboundBytesReceived = 0;
    this.zeroInboundBytesStreak = 0;

    this.qualityMonitorInterval = setInterval(async () => {
      if (!this.peerConnection || !this.activeCallId) {
        clearInterval(this.qualityMonitorInterval);
        this.qualityMonitorInterval = null;
        return;
      }
      try {
        const stats = await this.peerConnection.getStats();
        let rttMs = 0;
        let packetsReceived = 0;
        let packetsLost = 0;
        let bytesReceived = 0;

        stats.forEach((report) => {
          if (report.type === 'candidate-pair' && report.state === 'succeeded' && typeof report.currentRoundTripTime === 'number') {
            rttMs = Math.round(report.currentRoundTripTime * 1000);
          } else if (report.type === 'inbound-rtp' && (report.kind === 'audio' || report.mediaType === 'audio')) {
            packetsReceived += Number(report.packetsReceived || 0);
            packetsLost += Math.max(0, Number(report.packetsLost || 0));
            bytesReceived += Number(report.bytesReceived || 0);
          }
        });

        const deltaRecv = Math.max(0, packetsReceived - (this.prevInboundPacketsReceived || 0));
        const deltaLost = Math.max(0, packetsLost - (this.prevInboundPacketsLost || 0));
        const deltaBytes = Math.max(0, bytesReceived - (this.prevInboundBytesReceived || 0));

        this.prevInboundPacketsReceived = packetsReceived;
        this.prevInboundPacketsLost = packetsLost;
        this.prevInboundBytesReceived = bytesReceived;

        const deltaTotal = deltaRecv + deltaLost;
        const lossPercent = deltaTotal >= 5 ? (deltaLost * 100) / deltaTotal : 0;

        let bars = 4;
        if ((rttMs > 0 && rttMs > 450) || lossPercent > 8) bars = 1;
        else if ((rttMs > 0 && rttMs > 280) || lossPercent > 4) bars = 2;
        else if ((rttMs > 0 && rttMs > 150) || lossPercent > 1.5) bars = 3;

        const isVideo = this.activeCallType === 'VIDEO';
        const badge = bars >= 4 ? (isVideo ? 'HD Video' : 'HD Audio') : (bars === 3 ? 'Good' : 'Weak Network');

        this.configureAudioSenderForHdVoice(bars);

        // 4-second Dead-Air Watchdog (2 consecutive 2s ticks with 0 inbound bytes while active and not on hold)
        if (this.callStatus === 'ANSWERED' && !this.isOnHold && !this.isCallHeld) {
          if (bytesReceived > 0 && deltaBytes === 0) {
            this.zeroInboundBytesStreak = (this.zeroInboundBytesStreak || 0) + 1;
            if (this.zeroInboundBytesStreak === 2 && this.activeCallId) {
              this.zeroInboundBytesStreak = 0;
              console.warn('[WebRtcEngine] Dead-air detected for 4s — triggering seamless ICE restart');
              if (isCaller) {
                this.triggerCallerIceRestart(this.activeCallId);
              } else {
                updateDoc(doc(db, 'calls', this.activeCallId), { iceRestartRequested: Date.now() }).catch(() => {});
              }
            }
          } else if (deltaBytes > 0) {
            this.zeroInboundBytesStreak = 0;
          }
        }

        if (this.onCallQualityChange) {
          this.onCallQualityChange({
            bars,
            rttMs,
            lossPercent: Math.round(lossPercent * 10) / 10,
            badge
          });
        }
      } catch (_) {}
    }, 2000);
  }

  async triggerCallerIceRestart(callId) {
    if (!this.peerConnection || !callId || this.activeCallId !== callId) return;
    const now = Date.now();
    if (this.lastIceRestartTriggerMs && (now - this.lastIceRestartTriggerMs) < 1500) return;
    this.lastIceRestartTriggerMs = now;
    try {
      this.hasProcessedAnswer = false;
      this.localGatheredCandidates = [];
      this.peerConnection.restartIce();
      const rawOffer = await this.peerConnection.createOffer({ iceRestart: true });
      const offerDescription = { type: rawOffer.type, sdp: this.preferOpusAndEnableFec(rawOffer.sdp) };
      await this.peerConnection.setLocalDescription(offerDescription);
      const callRef = doc(db, 'calls', callId);
      await updateDoc(callRef, {
        offer: { type: offerDescription.type, sdp: offerDescription.sdp },
        offerSdp: offerDescription.sdp
      });
      if (this.activePeerTarget) {
        this.triggerPushNotification(this.activePeerTarget, this.activeCallType || 'AUDIO', callId, 'call_offer', {
          offerSdp: offerDescription.sdp
        });
      }
    } catch (e) {
      console.error("ICE Restart failed:", e);
    }
  }

  async lookupUser(phoneNumber) {
    if (!phoneNumber) return null;
    const variations = [phoneNumber];
    const cleanDigits = phoneNumber.replace(/[^0-9]/g, '');
    if (cleanDigits) {
      variations.push(cleanDigits);
      if (cleanDigits.length > 10) {
        variations.push(cleanDigits.slice(-10));
      }
      if (!phoneNumber.startsWith('+')) {
        variations.push('+' + phoneNumber);
      }
    }
    const distinctVariations = Array.from(new Set(variations)).slice(0, 10);

    try {
      const q = query(collection(db, 'users'), where('phoneNumber', 'in', distinctVariations));
      const snapshot = await getDocs(q);
      if (!snapshot.empty) {
        const d = snapshot.docs[0].data();
        if (d && d.profilePictureUrl) d.profilePictureUrl = formatAvatarUrl(d.profilePictureUrl);
        return d;
      }
    } catch (e) {
      console.warn("Query by variations failed, falling back to direct get:", e);
    }

    try {
      const docSnap = await getDoc(doc(db, 'users', phoneNumber));
      if (docSnap.exists()) {
        const d = docSnap.data();
        if (d && d.profilePictureUrl) d.profilePictureUrl = formatAvatarUrl(d.profilePictureUrl);
        return d;
      }
    } catch (e) {
      console.warn("Direct lookup failed:", e);
    }
    return null;
  }

  async getRegisteredUsers() {
    try {
      const q = query(collection(db, 'users'));
      const snapshot = await getDocs(q);
      return snapshot.docs.map(doc => {
        const data = doc.data() || {};
        const phone = data.phoneNumber || doc.id || '';
        return {
          id: doc.id,
          displayName: data.displayName || phone || 'Unknown User',
          ...data,
          profilePictureUrl: formatAvatarUrl(data.profilePictureUrl) || '',
          phoneNumber: String(phone)
        };
      });
    } catch (e) {
      console.error("Error fetching registered users:", e);
      return [];
    }
  }

  async getCallHistory() {
    if (!this.currentUser || !this.currentUser.phoneNumber) return [];
    
    try {
      const callerQuery = query(collection(db, 'calls'), where('callerNumber', '==', this.currentUser.phoneNumber));
      const calleeQuery = query(collection(db, 'calls'), where('calleeNumber', '==', this.currentUser.phoneNumber));
      
      const [callerSnap, calleeSnap] = await Promise.all([getDocs(callerQuery), getDocs(calleeQuery)]);
      
      const calls = [];
      callerSnap.forEach(doc => {
        const d = doc.data() || {};
        calls.push({
          id: doc.id,
          ...d,
          callerProfilePic: formatAvatarUrl(d.callerProfilePic) || '',
          calleeProfilePic: formatAvatarUrl(d.calleeProfilePic) || ''
        });
      });
      calleeSnap.forEach(doc => {
        if (!calls.find(c => c.id === doc.id)) {
          const d = doc.data() || {};
          calls.push({
            id: doc.id,
            ...d,
            callerProfilePic: formatAvatarUrl(d.callerProfilePic) || '',
            calleeProfilePic: formatAvatarUrl(d.calleeProfilePic) || ''
          });
        }
      });
      
      return calls.sort((a, b) => {
        const timeA = a.createdAt?.seconds ? a.createdAt.seconds * 1000 : (Number(a.createdAt) || 0);
        const timeB = b.createdAt?.seconds ? b.createdAt.seconds * 1000 : (Number(b.createdAt) || 0);
        return timeB - timeA;
      });
    } catch (e) {
      console.error("Error fetching call history:", e);
      return [];
    }
  }

  async registerUser(phoneNumber, displayName, profilePictureUrl = '', statusMessage = '', linkedSessionId = '') {
    console.info('[USER_REGISTRATION] Starting Web registration/login flow for:', phoneNumber);
    let webToken = null;
    try {
      if (typeof window !== 'undefined' && 'Notification' in window && 'serviceWorker' in navigator && messaging) {
        const permission = await Notification.requestPermission();
        if (permission === 'granted') {
          const registration = await navigator.serviceWorker.register('/firebase-messaging-sw.js');
          await navigator.serviceWorker.ready;
          webToken = await getToken(messaging, { 
            vapidKey: 'BItSp6sbgw96jK3fsvISihhymmDj-XTx9uAHvNaiPwgqCdxtTPH96umi2khxaPmNBfHh2c_KwkeTbW5sbNoty8k',
            serviceWorkerRegistration: registration
          });
          console.log('✅ FCM WebPush token obtained on registration:', webToken?.substring(0, 15) + '...');
        }
      }
    } catch (e) {
      console.error('Failed to get FCM web token on registration:', e);
    }

    let publicKey = '';
    try {
      publicKey = await chatCryptoWeb.getMyPublicKeyBase64();
    } catch (e) {
      console.warn('Failed to get E2EE public key during registration:', e);
    }

    let stableWebDeviceId = '';
    try {
      stableWebDeviceId = localStorage.getItem('lksWebDeviceId') || '';
      if (!stableWebDeviceId) {
        stableWebDeviceId = 'web-device-' + Math.random().toString(36).substring(2, 10);
        localStorage.setItem('lksWebDeviceId', stableWebDeviceId);
      }
    } catch {
      stableWebDeviceId = 'web-device-' + Math.random().toString(36).substring(2, 10);
    }

    const cleanPhone = phoneNumber.replace(/[^0-9]/g, '');
    const userRef = doc(db, 'users', phoneNumber);
    let existingData = null;
    try {
      const userSnap = await getDoc(userRef);
      if (userSnap.exists()) {
        existingData = userSnap.data() || {};
      }
    } catch (e) {
      console.warn('[USER_REGISTRATION] Firestore SDK getDoc failed, trying HTTPS REST fallback:', e?.message);
      try {
        const restResp = await fetch(
          `https://firestore.googleapis.com/v1/projects/lks-dialer/databases/(default)/documents/users/${encodeURIComponent(phoneNumber)}`
        );
        if (restResp.ok) {
          const restJson = await restResp.json();
          const f = restJson?.fields || {};
          existingData = {
            phoneNumber: f.phoneNumber?.stringValue || phoneNumber,
            displayName: f.displayName?.stringValue || displayName,
            registeredDeviceId: f.registeredDeviceId?.stringValue || '',
            profilePictureUrl: f.profilePictureUrl?.stringValue || '',
            statusMessage: f.statusMessage?.stringValue || ''
          };
        }
      } catch (restErr) {
        console.warn('[USER_REGISTRATION] HTTPS REST user lookup fallback failed:', restErr?.message);
      }
    }

    const now = Date.now();
    // CRITICAL ANTI-HIJACK FIX: Never overwrite a primary Android device's `registeredDeviceId` when linking or signing in from Web.
    const preservedDeviceId = (existingData && existingData.registeredDeviceId)
      ? existingData.registeredDeviceId
      : (linkedSessionId ? `web-session-${linkedSessionId}` : stableWebDeviceId);

    const userData = {
      phoneNumber,
      displayName: displayName || existingData?.displayName || phoneNumber,
      registeredDeviceId: preservedDeviceId,
      isOnline: true,
      online: true,
      lastSeen: now,
      createdAt: existingData?.createdAt || now,
      ...(profilePictureUrl && { profilePictureUrl }),
      ...(statusMessage && { statusMessage }),
      ...(linkedSessionId && { linkedSessionId }),
      ...(webToken && { webToken }),
      ...(publicKey && { publicKey })
    };

    const syncViaRestFallback = async (targetDocId, payloadObj) => {
      try {
        const fields = {};
        const maskParams = [];
        Object.entries(payloadObj).forEach(([k, v]) => {
          if (v === undefined || v === null) return;
          maskParams.push(`updateMask.fieldPaths=${encodeURIComponent(k)}`);
          if (typeof v === 'boolean') fields[k] = { booleanValue: v };
          else if (typeof v === 'number') fields[k] = { integerValue: String(Math.trunc(v)) };
          else if (Array.isArray(v)) {
            fields[k] = { arrayValue: { values: v.map(item => ({ stringValue: String(item) })) } };
          } else {
            fields[k] = { stringValue: String(v) };
          }
        });
        const url = `https://firestore.googleapis.com/v1/projects/lks-dialer/databases/(default)/documents/users/${encodeURIComponent(targetDocId)}?${maskParams.join('&')}`;
        const resp = await fetch(url, {
          method: 'PATCH',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ fields })
        });
        return resp.ok;
      } catch (err) {
        console.warn('[USER_REGISTRATION] REST PATCH fallback failed for', targetDocId, err?.message);
        return false;
      }
    };

    if (existingData) {
      const updatePayload = {
        registeredDeviceId: preservedDeviceId,
        isOnline: true,
        online: true,
        lastSeen: now,
        ...(profilePictureUrl && { profilePictureUrl }),
        ...(statusMessage && { statusMessage }),
        ...(linkedSessionId && { linkedSessionId }),
        ...(webToken && { webToken }),
        ...(publicKey && { publicKey })
      };
      try {
        await setDoc(userRef, updatePayload, { merge: true });
        console.info('[USER_REGISTRATION] Existing user synced via Firestore SDK:', phoneNumber);
      } catch (e) {
        console.warn('[USER_REGISTRATION] Firestore SDK update failed, using REST fallback:', e?.message);
        await syncViaRestFallback(phoneNumber, updatePayload);
      }
      this.setCurrentUser({
        ...existingData,
        ...userData,
        blockedNumbers: existingData.blockedNumbers || []
      });
    } else {
      userData.blockedNumbers = [];
      try {
        await setDoc(userRef, userData, { merge: true });
        console.info('[USER_REGISTRATION] New user created via Firestore SDK:', phoneNumber);
      } catch (e) {
        console.warn('[USER_REGISTRATION] Firestore SDK create failed, using REST fallback:', e?.message);
        await syncViaRestFallback(phoneNumber, userData);
      }
      this.setCurrentUser(userData);
    }

    // Also persist webToken and publicKey on clean phone variation so lookup from Android or Web never misses
    if (cleanPhone && cleanPhone !== phoneNumber) {
      const variantPayload = {
        ...(webToken && { webToken }),
        ...(publicKey && { publicKey }),
        phoneNumber: cleanPhone,
        displayName: userData.displayName,
        registeredDeviceId: preservedDeviceId,
        isOnline: true,
        online: true,
        lastSeen: now
      };
      try {
        await setDoc(doc(db, 'users', cleanPhone), variantPayload, { merge: true });
      } catch {
        await syncViaRestFallback(cleanPhone, variantPayload);
      }
    }

    this.listenForIncomingCalls();
    return this.currentUser;
  }

  async initWebPush() {
    if (!this.currentUser) return;
    try {
      if (typeof window === 'undefined' || !('Notification' in window) || !('serviceWorker' in navigator) || !messaging) {
        return;
      }
      const permission = await Notification.requestPermission();
      if (permission === 'granted') {
        const registration = await navigator.serviceWorker.register('/firebase-messaging-sw.js');
        await navigator.serviceWorker.ready;
        const webToken = await getToken(messaging, { 
          vapidKey: 'BItSp6sbgw96jK3fsvISihhymmDj-XTx9uAHvNaiPwgqCdxtTPH96umi2khxaPmNBfHh2c_KwkeTbW5sbNoty8k',
          serviceWorkerRegistration: registration
        });
        if (webToken) {
          const phone = this.currentUser.phoneNumber;
          const cleanPhone = phone.replace(/[^0-9]/g, '');

          await setDoc(doc(db, 'users', phone), { webToken }, { merge: true });
          if (cleanPhone && cleanPhone !== phone) {
            await setDoc(doc(db, 'users', cleanPhone), { webToken }, { merge: true });
          }

          this.currentUser.webToken = webToken;
          localStorage.setItem('lksDialerUser', JSON.stringify(this.currentUser));
          console.log('✅ Web push token registered & synced to Firestore:', webToken.substring(0, 15) + '...');
        }
      }
    } catch (e) {
      console.error('Failed to init web push:', e);
    }
  }

  async updateProfile(displayName, profilePictureUrl) {
    if (!this.currentUser) return;
    
    const userRef = doc(db, 'users', this.currentUser.phoneNumber);
    const updates = {};
    if (displayName) updates.displayName = displayName;
    if (profilePictureUrl !== undefined) updates.profilePictureUrl = profilePictureUrl;
    
    await updateDoc(userRef, updates);
    
    this.setCurrentUser({
      ...this.currentUser,
      ...updates
    });
    
    return this.currentUser;
  }

  async updateCallerTune(tuneData) {
    if (!this.currentUser) return;
    const userRef = doc(db, 'users', this.currentUser.phoneNumber);
    // NOTE: We store URL only in Firestore (not Base64) to stay under Firestore 1MB doc limit.
    // The callerTuneAudioBase64 is kept in memory for local use but NOT written to Firestore from web.
    const updates = {
      callerTuneTitle: tuneData.title || "",
      callerTuneArtist: tuneData.artist || "",
      callerTuneUrl: tuneData.audioUrl || "",
      callerTuneAudioBase64: "",   // never write large base64 to Firestore from web
      callerTuneSource: tuneData.source || "DEFAULT",
      callerTuneStartMs: tuneData.startMs || 0,
      callerTuneEndMs: tuneData.endMs || 30000
    };
    // Use setDoc+merge so it works even if the user doc was created before these fields existed
    await setDoc(userRef, updates, { merge: true });
    this.setCurrentUser({
      ...this.currentUser,
      ...updates,
      // Keep base64 in local state for in-app preview playback only
      callerTuneAudioBase64: tuneData.audioBase64 || ""
    });
    return this.currentUser;
  }

  async removeCallerTune() {
    if (!this.currentUser) return;
    const userRef = doc(db, 'users', this.currentUser.phoneNumber);
    const updates = {
      callerTuneTitle: "",
      callerTuneArtist: "",
      callerTuneUrl: "",
      callerTuneAudioBase64: "",
      callerTuneSource: "DEFAULT",
      callerTuneStartMs: 0,
      callerTuneEndMs: 0
    };
    await setDoc(userRef, updates, { merge: true });
    this.setCurrentUser({
      ...this.currentUser,
      ...updates
    });
    return this.currentUser;
  }

  isNumberBlocked(phoneNumber) {
    if (!this.currentUser || !this.currentUser.blockedNumbers) return false;
    const clean = String(phoneNumber || '').replace(/[^0-9]/g, '');
    if (!clean) return false;
    return this.currentUser.blockedNumbers.some(b => {
      const bClean = String(b || '').replace(/[^0-9]/g, '');
      if (!bClean) return false;
      return bClean === clean || (bClean.length >= 10 && clean.length >= 10 && bClean.slice(-10) === clean.slice(-10));
    });
  }

  async blockNumber(phoneNumber) {
    if (!this.currentUser || !phoneNumber) return;
    const clean = String(phoneNumber).replace(/[^0-9+]/g, '');
    const current = this.currentUser.blockedNumbers || [];
    if (current.includes(clean)) return;

    const updated = [...current, clean];
    const userRef = doc(db, 'users', this.currentUser.phoneNumber);
    await updateDoc(userRef, { blockedNumbers: updated });

    this.currentUser.blockedNumbers = updated;
    localStorage.setItem('lksDialerUser', JSON.stringify(this.currentUser));
  }

  async unblockNumber(phoneNumber) {
    if (!this.currentUser || !phoneNumber) return;
    const current = this.currentUser.blockedNumbers || [];
    const updated = current.filter(b => !numbersMatch(b, phoneNumber));

    const userRef = doc(db, 'users', this.currentUser.phoneNumber);
    await updateDoc(userRef, { blockedNumbers: updated });

    this.currentUser.blockedNumbers = updated;
    localStorage.setItem('lksDialerUser', JSON.stringify(this.currentUser));
  }

  async startCall(calleeNumber, callType = 'AUDIO') {
    const callee = await this.lookupUser(calleeNumber);
    if (!callee) throw new Error("User not found on LKS-DIALER");

    if (!this.userCache) this.userCache = {};
    if (callee.phoneNumber) this.userCache[callee.phoneNumber] = callee;
    this.userCache[calleeNumber] = callee;

    await this.setupLocalStream(callType);
    this.createPeerConnection(true);

    this.activeCallId = crypto.randomUUID();
    this.activeCallType = callType;
    this.activePeerTarget = callee;
    this.callStatus = 'CALLING';
    const callDoc = doc(db, 'calls', this.activeCallId);
    
    this.processedCandidateSet = new Set();
    this.localGatheredCandidates = [];
    this.peerConnection.onicecandidate = (event) => {
      if (event.candidate) {
        addDoc(collection(callDoc, 'candidates'), {
          serverUrl: "",
          sdpMid: event.candidate.sdpMid,
          sdpMLineIndex: event.candidate.sdpMLineIndex,
          sdpCandidate: event.candidate.candidate,
          type: 'offerCandidate'
        });
        const compact = `${event.candidate.sdpMid ?? '0'}|${event.candidate.sdpMLineIndex ?? 0}|${event.candidate.candidate}`;
        this.localGatheredCandidates.push(compact);
        updateDoc(callDoc, { callerCandidates: arrayUnion(compact) }).catch(() => {});
      }
    };

    const rawOffer = await this.peerConnection.createOffer();
    const offerDescription = { type: rawOffer.type, sdp: this.preferOpusAndEnableFec(rawOffer.sdp) };
    await this.peerConnection.setLocalDescription(offerDescription);

    // Wait up to 120ms for initial TURN relay / srflx candidates so Android receives them in the first push & doc write
    let waitedMs = 0;
    while (waitedMs < 120 && !this.localGatheredCandidates.some(c => c.includes('typ relay'))) {
      await new Promise(r => setTimeout(r, 20));
      waitedMs += 20;
    }
    const prioritizedCallerCands = this.prioritizeCandidates(this.localGatheredCandidates).slice(0, 12);

    const callData = {
      callId: this.activeCallId,
      callerNumber: this.currentUser.phoneNumber,
      callerName: this.currentUser.displayName,
      callerProfilePic: this.currentUser.profilePictureUrl || "",
      calleeNumber: callee.phoneNumber,
      calleeName: callee.displayName,
      calleeProfilePic: callee.profilePictureUrl || "",
      callType: callType,
      status: "CALLING",
      offer: { type: offerDescription.type, sdp: offerDescription.sdp },
      offerSdp: offerDescription.sdp,
      callerCandidates: prioritizedCallerCands,
      callerFcmToken: this.currentUser?.fcmToken || "",
      callerWebToken: this.currentUser?.webToken || "",
      calleeFcmToken: callee.fcmToken || "",
      calleeWebToken: callee.webToken || "",
      callerTuneTitle: callee.callerTuneTitle || "",
      callerTuneUrl: callee.callerTuneUrl || "",
      createdAt: Date.now(),
      timestamp: serverTimestamp() // Keeping this just in case, but Android uses createdAt
    };

    if (this.onCallStateChange) {
      this.onCallStateChange({ id: this.activeCallId, ...callData, connectionStatusText: "Calling..." });
    }

    await setDoc(callDoc, callData);
    
    // Play connecting tone ("tuk... tuk...") and pre-load callee's caller tune in background
    callSounds.startConnectingTone();
    callSounds.prepareCallerTune(callee.callerTuneAudioBase64, callee.callerTuneUrl, callee.callerTuneStartMs || 0);

    // Trigger Push Notification via Cloudflare Worker with in-band offerSdp + initial candidates
    const initialCandsStr = prioritizedCallerCands
      .filter(c => c.includes('typ relay') || c.includes('typ srflx'))
      .slice(0, 8)
      .join(';;;');
    this.triggerPushNotification(callee, callType, this.activeCallId, "incoming_call", {
      offerSdp: offerDescription.sdp,
      candidates: initialCandsStr || undefined,
      createdAt: callData.createdAt
    });

    // Follow-up TURN relay candidate push watcher (at 350ms and 950ms) so Android on mobile data gets late TURN allocations
    const currentCallIdForCands = this.activeCallId;
    const sentPushCands = new Set(prioritizedCallerCands.filter(c => c.includes('typ relay') || c.includes('typ srflx')));
    for (const delayMs of [350, 950]) {
      setTimeout(() => {
        if (this.activeCallId !== currentCallIdForCands) return;
        const freshImportant = this.prioritizeCandidates(this.localGatheredCandidates)
          .filter(c => (c.includes('typ relay') || c.includes('typ srflx')) && !sentPushCands.has(c));
        if (freshImportant.length > 0) {
          freshImportant.forEach(c => sentPushCands.add(c));
          this.triggerPushNotification(callee, callType, currentCallIdForCands, "call_candidates", {
            candidates: freshImportant.slice(0, 10).join(';;;'),
            createdAt: callData.createdAt
          });
        }
      }, delayMs);
    }

    // Fallback RINGING after 3500ms so caller sees feedback if FCM is delayed
    const _optimisticCallId = this.activeCallId;
    setTimeout(() => {
      if (this.callStatus === 'CALLING' && this.activeCallId === _optimisticCallId) {
        console.log('[WebRtcEngine] Fallback RINGING: Callee acknowledgment delayed, switching to RINGING');
        updateDoc(callDoc, { status: 'RINGING' }).catch(() => {});
        if (this.onCallStateChange) this.onCallStateChange({ id: _optimisticCallId, status: 'RINGING', connectionStatusText: 'Ringing...' });
        this.callStatus = 'RINGING';
        callSounds.onCallRinging(callee.callerTuneAudioBase64, callee.callerTuneUrl, callee.callerTuneStartMs || 0);
      }
    }, 3500);

    // Listen for Answer and ICE candidates
    this.listenToActiveCall(callDoc, true);

    return this.activeCallId;
  }

  prioritizeCandidates(list) {
    if (!Array.isArray(list)) return [];
    return [...list].sort((a, b) => {
      const score = (c) => c.includes('typ relay') ? 0 : (c.includes('typ srflx') ? 1 : 2);
      return score(a) - score(b);
    });
  }

  async triggerPushNotification(callee, callType, callId, notificationType = "incoming_call", extra = {}) {
    try {
      const url = "https://lks-dialer-call-notifier.subhojit.workers.dev/call";
      const payload = { 
        token: callee?.fcmToken || null, // Android FCM Token
        webToken: callee?.webToken || null, // Web FCM Token
        callType: callType || "AUDIO", 
        callId, 
        callerName: this.currentUser?.displayName || "Unknown",
        callerNumber: this.currentUser?.phoneNumber || "",
        callerProfilePic: (this.currentUser?.profilePictureUrl && this.currentUser.profilePictureUrl.startsWith('http')) ? this.currentUser.profilePictureUrl : "",
        callerFcmToken: this.currentUser?.fcmToken || "",
        callerWebToken: this.currentUser?.webToken || "",
        type: notificationType
      };
      if (extra.offerSdp && extra.offerSdp.length < 3400) payload.offerSdp = extra.offerSdp;
      if (extra.answerSdp && extra.answerSdp.length < 3400) payload.answerSdp = extra.answerSdp;
      if (extra.candidates && extra.candidates.length < 1500) payload.candidates = extra.candidates;
      if (extra.callerTuneTitle) payload.callerTuneTitle = extra.callerTuneTitle;
      if (extra.callerTuneUrl) payload.callerTuneUrl = extra.callerTuneUrl;
      if (extra.callerTuneStartMs > 0) payload.callerTuneStartMs = extra.callerTuneStartMs;
      if (extra.createdAt > 0) payload.createdAt = extra.createdAt;
      if (extra.reason) payload.reason = extra.reason;

      await fetch(url, {
        method: "POST",
        headers: { "Content-Type": "application/json", "X-Worker-Secret": "LKS_DIALER_EsA2u7uNJMiE0ZhbtRUnzs7tkZPe4WvJ" },
        body: JSON.stringify(payload)
      });
    } catch (e) {
      console.error("Failed to send push notification:", e);
    }
  }

  listenForIncomingCalls() {
    if (this.incomingCallsUnsub) {
      try { this.incomingCallsUnsub(); } catch (_) {}
      this.incomingCallsUnsub = null;
    }
    if (!this.currentUser || !this.currentUser.phoneNumber) return;
    const phone = this.currentUser.phoneNumber;
    const variations = [phone];
    const cleanDigits = phone.replace(/[^0-9]/g, '');
    if (cleanDigits) {
      variations.push(cleanDigits);
      if (cleanDigits.length > 10) {
        variations.push(cleanDigits.slice(-10));
      }
      if (!phone.startsWith('+')) {
        variations.push('+' + phone);
      }
    }
    const distinctVariations = Array.from(new Set(variations)).slice(0, 10);

    const q = query(
      collection(db, 'calls'), 
      where('calleeNumber', 'in', distinctVariations),
      where('status', 'in', ['CALLING', 'RINGING'])
    );
    
    this.incomingCallsUnsub = onSnapshot(q, (snapshot) => {
      snapshot.docChanges().forEach(change => {
        if (change.type === 'added' || change.type === 'modified') {
          const data = change.doc.data();
          // Filter out stale/ghost call documents older than 32s (with 5-minute clock-skew tolerance)
          const createdMs = data.createdAt?.toMillis
            ? data.createdAt.toMillis()
            : (data.createdAt?.seconds ? data.createdAt.seconds * 1000 : Number(data.createdAt || 0));
          const callAgeMs = createdMs > 0 ? (Date.now() - createdMs) : 0;
          if (callAgeMs > 32000 && callAgeMs < 300000 && this.activeCallId !== change.doc.id) {
            console.warn('[WebRtcEngine] Ignoring stale ghost call document (>32s old):', change.doc.id, 'ageMs=', callAgeMs);
            updateDoc(change.doc.ref, { status: 'MISSED', endedAt: Date.now() }).catch(() => {});
            return;
          }
          // Check if caller is blocked
          if (data.callerNumber && this.isNumberBlocked(data.callerNumber)) {
            console.log("Incoming call auto-declined by Blocklist from:", data.callerNumber);
            updateDoc(change.doc.ref, { status: 'DECLINED', endedAt: Date.now() }).catch(() => {});
            return;
          }

          // 1. Telecom Call Glare / Simultaneous Call Collision Resolution:
          // If Web User A and Peer User B call each other at the exact same moment, resolve deterministically
          // using normalized 10-digit tie-breaker and auto-connect the winning call immediately!
          if (this.activeCallId && this.activeCallId !== change.doc.id && (this.callStatus === 'CALLING' || this.callStatus === 'RINGING')) {
            const currentPeerNumber = this.activePeerTarget?.phoneNumber || "";
            if (currentPeerNumber && data.callerNumber && numbersMatch(currentPeerNumber, data.callerNumber)) {
              const myClean = (this.currentUser?.phoneNumber || "").replace(/[^0-9]/g, '').slice(-10);
              const peerClean = String(data.callerNumber || "").replace(/[^0-9]/g, '').slice(-10);
              const weWinAsCaller = myClean !== peerClean ? (myClean > peerClean) : (this.activeCallId > change.doc.id);
              console.log(`⚡ [WebRtcEngine] Call Glare detected between ${myClean} and ${peerClean} (weWinAsCaller=${weWinAsCaller})`);
              if (weWinAsCaller) {
                // We win as Caller: keep our outgoing call alive and retire peer's duplicate incoming call doc
                updateDoc(change.doc.ref, { status: 'DECLINED', reason: 'glare_merged', endedAt: Date.now() }).catch(() => {});
                return;
              } else {
                // We yield as Callee: retire our losing outgoing call and auto-answer peer's incoming call immediately!
                const losingCallId = this.activeCallId;
                updateDoc(doc(db, 'calls', losingCallId), { status: 'ENDED', reason: 'glare_merged', endedAt: Date.now() }).catch(() => {});
                this.cleanupSilentForGlare();
                const incomingOffer = data.offer || (data.offerSdp ? { type: 'offer', sdp: data.offerSdp } : null);
                if (this.onCallStateChange) {
                  this.onCallStateChange({ id: change.doc.id, ...data, status: 'ANSWERED', connectionStatusText: 'Connecting...' });
                }
                this.acceptCall(change.doc.id, incomingOffer, data.callType || 'AUDIO').catch(err => {
                  console.error('[WebRtcEngine] Glare auto-answer failed:', err);
                });
                return;
              }
            } else {
              // 2. Third-party call while already on an active or outgoing call with someone else -> auto-reject with 'busy'
              console.log('[WebRtcEngine] User is busy on another call — auto-rejecting third-party call:', change.doc.id);
              updateDoc(change.doc.ref, { status: 'DECLINED', reason: 'busy', endedAt: Date.now() }).catch(() => {});
              if (data.callerFcmToken || data.callerWebToken) {
                this.triggerPushNotification(
                  { fcmToken: data.callerFcmToken || "", webToken: data.callerWebToken || "" },
                  data.callType || "AUDIO",
                  change.doc.id,
                  "call_declined",
                  { reason: "busy" }
                );
              }
              return;
            }
          } else if (this.activeCallId && this.activeCallId !== change.doc.id && this.callStatus === 'ANSWERED') {
            // Already in a connected call with someone -> auto-reject new incoming call with 'busy'
            updateDoc(change.doc.ref, { status: 'DECLINED', reason: 'busy', endedAt: Date.now() }).catch(() => {});
            if (data.callerFcmToken || data.callerWebToken) {
              this.triggerPushNotification(
                { fcmToken: data.callerFcmToken || "", webToken: data.callerWebToken || "" },
                data.callType || "AUDIO",
                change.doc.id,
                "call_declined",
                { reason: "busy" }
              );
            }
            return;
          }

          // Update status to RINGING to notify caller, including callee's Caller Tune if configured
          if (data.status === 'CALLING') {
            const ringUpdates = { status: 'RINGING' };
            if (this.currentUser?.callerTuneTitle) {
              ringUpdates.callerTuneTitle = this.currentUser.callerTuneTitle;
              if (this.currentUser.callerTuneAudioBase64) ringUpdates.callerTuneAudioBase64 = this.currentUser.callerTuneAudioBase64;
              if (this.currentUser.callerTuneUrl) ringUpdates.callerTuneUrl = this.currentUser.callerTuneUrl;
            }
            if (this.currentUser?.callerTuneStartMs !== undefined) ringUpdates.callerTuneStartMs = this.currentUser.callerTuneStartMs;
            if (this.currentUser?.callerTuneEndMs !== undefined) ringUpdates.callerTuneEndMs = this.currentUser.callerTuneEndMs;
            updateDoc(change.doc.ref, ringUpdates);

            // Also send instant FCM 'call_ringing' push to Android caller (<150ms ringing feedback)
            if (data.callerFcmToken || data.callerWebToken) {
              this.triggerPushNotification(
                { fcmToken: data.callerFcmToken || "", webToken: data.callerWebToken || "" },
                data.callType || "AUDIO",
                change.doc.id,
                "call_ringing",
                {
                  callerTuneTitle: this.currentUser?.callerTuneTitle || undefined,
                  callerTuneUrl: this.currentUser?.callerTuneUrl || undefined,
                  callerTuneStartMs: this.currentUser?.callerTuneStartMs || 0
                }
              );
            }
          }
          if (this.onCallStateChange) this.onCallStateChange({ id: change.doc.id, ...data });
        } else if (change.type === 'removed') {
          // Call doc fell out of CALLING/RINGING query (status changed) → call was ended by caller
          if (this.activeCallId === change.doc.id) return;
          console.log('[WebRtcEngine] Call removed from incoming query (caller ended):', change.doc.id);
          callSounds.stopRingbackTone();
          if (this.onCallStateChange) this.onCallStateChange({ id: change.doc.id, status: 'REMOVED' });
        }
      });
    });
  }

  async resolvePeerTokens(phoneNumber, fcmHint = "", webHint = "") {
    if (fcmHint || webHint) return { phoneNumber, fcmToken: fcmHint, webToken: webHint };
    if (!phoneNumber) return { phoneNumber: "", fcmToken: "", webToken: "" };
    const cached = this.userCache?.[phoneNumber];
    if (cached && (cached.fcmToken || cached.webToken)) return cached;
    try {
      const user = await this.lookupUser(phoneNumber);
      if (user) {
        if (!this.userCache) this.userCache = {};
        this.userCache[phoneNumber] = user;
        return user;
      }
    } catch (_) {}
    return { phoneNumber, fcmToken: "", webToken: "" };
  }

  async acceptCall(callId, offer, callType) {
    this.activeCallId = callId;
    this.activeCallType = callType || 'AUDIO';
    this.callStatus = 'ANSWERED';
    callSounds.stopRingbackTone();
    const callDoc = doc(db, 'calls', callId);

    // Immediately mark status as ANSWERED in Firestore so caller screen switches to Speak Mode immediately (<100ms)
    updateDoc(callDoc, {
      status: "ANSWERED",
      answeredAt: Date.now()
    }).catch(e => console.warn("Initial answered status update:", e));

    let callDocData = null;
    try {
      const snap = await getDoc(callDoc);
      callDocData = snap.data() || null;
    } catch (_) {}

    let targetCaller = null;
    if (callDocData?.callerNumber) {
      targetCaller = await this.resolvePeerTokens(
        callDocData.callerNumber,
        callDocData.callerFcmToken,
        callDocData.callerWebToken
      );
      this.activePeerTarget = targetCaller;
    }

    let offerObj = offer || (callDocData?.offerSdp ? { type: 'offer', sdp: callDocData.offerSdp } : callDocData?.offer);
    if (!offerObj) {
      for (let attempt = 0; attempt < 12; attempt++) {
        const snap = await getDoc(callDoc);
        const data = snap.data();
        if (data && (data.offerSdp || data.offer)) {
          callDocData = data;
          offerObj = data.offer || { type: 'offer', sdp: data.offerSdp };
          break;
        }
        await new Promise(r => setTimeout(r, 250));
      }
    }
    
    await this.setupLocalStream(callType);
    this.createPeerConnection(false);

    this.processedCandidateSet = new Set();
    this.localGatheredCandidates = [];
    this.peerConnection.onicecandidate = (event) => {
      if (event.candidate) {
        addDoc(collection(callDoc, 'candidates'), {
          serverUrl: "",
          sdpMid: event.candidate.sdpMid,
          sdpMLineIndex: event.candidate.sdpMLineIndex,
          sdpCandidate: event.candidate.candidate,
          type: 'answerCandidate'
        });
        const compact = `${event.candidate.sdpMid ?? '0'}|${event.candidate.sdpMLineIndex ?? 0}|${event.candidate.candidate}`;
        this.localGatheredCandidates.push(compact);
        updateDoc(callDoc, { calleeCandidates: arrayUnion(compact) }).catch(() => {});
      }
    };

    if (offerObj) {
      await this.peerConnection.setRemoteDescription(new RTCSessionDescription(offerObj));
      this.hasProcessedOffer = true;
      if (Array.isArray(callDocData?.callerCandidates) && callDocData.callerCandidates.length > 0) {
        this.ingestCompactCandidates(callDocData.callerCandidates);
      }
    } else {
      console.error("No valid offer found to accept the call!");
      return;
    }
    const rawAnswer = await this.peerConnection.createAnswer();
    const answerDescription = { type: rawAnswer.type, sdp: this.preferOpusAndEnableFec(rawAnswer.sdp) };
    await this.peerConnection.setLocalDescription(answerDescription);

    // Wait up to 140ms for TURN relay (`typ relay`) candidates so Android caller gets answerSdp + TURN candidates in one atomic push
    let waitedMs = 0;
    while (waitedMs < 140 && !this.localGatheredCandidates.some(c => c.includes('typ relay'))) {
      await new Promise(r => setTimeout(r, 20));
      waitedMs += 20;
    }
    const prioritizedCalleeCands = this.prioritizeCandidates(this.localGatheredCandidates).slice(0, 12);

    const answerUpdate = {
      answer: { type: answerDescription.type, sdp: answerDescription.sdp },
      answerSdp: answerDescription.sdp,
      status: "ANSWERED",
      answeredAt: Date.now()
    };
    if (prioritizedCalleeCands.length > 0) {
      answerUpdate.calleeCandidates = arrayUnion(...prioritizedCalleeCands);
    }
    await updateDoc(callDoc, answerUpdate);

    // Send in-band answerSdp + prioritized TURN/srflx candidates push to Android caller (<200ms cross-network connect)
    if (targetCaller && (targetCaller.fcmToken || targetCaller.webToken)) {
      const candsStr = prioritizedCalleeCands
        .filter(c => c.includes('typ relay') || c.includes('typ srflx'))
        .slice(0, 10)
        .join(';;;');
      this.triggerPushNotification(targetCaller, callType, callId, 'call_answered', {
        answerSdp: answerDescription.sdp,
        candidates: candsStr || undefined
      });
      // Follow-up TURN relay push at 400ms if relay allocation completed after 140ms
      const activeIdForAnswer = callId;
      const hadRelayInitially = prioritizedCalleeCands.some(c => c.includes('typ relay'));
      setTimeout(() => {
        if (this.activeCallId !== activeIdForAnswer) return;
        const relayAndSrflx = this.prioritizeCandidates(this.localGatheredCandidates)
          .filter(c => c.includes('typ relay') || c.includes('typ srflx'))
          .slice(0, 10);
        if (!hadRelayInitially && relayAndSrflx.some(c => c.includes('typ relay'))) {
          this.triggerPushNotification(targetCaller, callType, activeIdForAnswer, 'call_answered', {
            answerSdp: answerDescription.sdp,
            candidates: relayAndSrflx.join(';;;')
          });
        }
      }, 400);
    }

    if (this.remoteStream) {
      this.remoteStream.getAudioTracks().forEach(t => { t.enabled = true; });
    }

    this.listenToActiveCall(callDoc, false);
  }

  async endCall() {
    callSounds.stopRingbackTone();
    callSounds.playCallEndedTone();
    const callId = this.activeCallId;
    const currentStatus = this.callStatus;
    const isUnanswered = currentStatus === 'CALLING' || currentStatus === 'RINGING';
    const endStatus = isUnanswered ? 'MISSED' : 'ENDED';

    // Instant local cleanup (<10ms) so UI resets immediately
    this.cleanup();

    if (callId) {
      const callDocRef = doc(db, 'calls', callId);
      updateDoc(callDocRef, { status: endStatus, endedAt: Date.now() }).catch(e => {
        console.warn('Failed to update call status:', e);
      });

      // Background push notification to the OTHER party (whether Web was caller or callee)
      (async () => {
        try {
          const callSnap = await getDoc(callDocRef);
          const callData = callSnap.data();
          if (!callData) return;
          const myPhone = this.currentUser?.phoneNumber || "";
          const isCaller = Boolean(myPhone && (callData.callerNumber === myPhone || numbersMatch(callData.callerNumber, myPhone)));
          const otherNum = isCaller ? callData.calleeNumber : callData.callerNumber;
          const otherFcm = isCaller ? callData.calleeFcmToken : callData.callerFcmToken;
          const otherWeb = isCaller ? callData.calleeWebToken : callData.callerWebToken;
          if (otherNum) {
            const targetUser = await this.resolvePeerTokens(otherNum, otherFcm, otherWeb);
            if (targetUser.fcmToken || targetUser.webToken) {
              if (isCaller && isUnanswered) {
                this.triggerPushNotification(targetUser, callData.callType, callId, 'cancel_call');
                this.triggerPushNotification(targetUser, callData.callType, callId, 'missed_call');
              } else {
                this.triggerPushNotification(targetUser, callData.callType, callId, 'call_ended');
              }
            }
          }
        } catch (e) {
          console.warn('Failed to send end/cancel/missed push:', e);
        }
      })();
    }
  }

  async declineCall(callId) {
    callSounds.stopRingbackTone();
    callSounds.playCallEndedTone();
    this.cleanup();
    if (callId) {
      const callDocRef = doc(db, 'calls', callId);
      updateDoc(callDocRef, { status: 'DECLINED', endedAt: Date.now() }).catch(() => {});
      (async () => {
        try {
          const snap = await getDoc(callDocRef);
          const data = snap.data();
          if (data?.callerNumber) {
            const targetCaller = await this.resolvePeerTokens(
              data.callerNumber,
              data.callerFcmToken,
              data.callerWebToken
            );
            if (targetCaller.fcmToken || targetCaller.webToken) {
              this.triggerPushNotification(targetCaller, data.callType || 'AUDIO', callId, 'call_declined');
            }
          }
        } catch (_) {}
      })();
    }
  }

  cleanup() {
    callSounds.resetAll();
    this.isOnHold = false;
    this.isCallHeld = false;
    this.callStatus = 'IDLE';
    if (this.qualityMonitorInterval) {
      clearInterval(this.qualityMonitorInterval);
      this.qualityMonitorInterval = null;
    }
    if (this.activeCallPollingInterval) {
      clearInterval(this.activeCallPollingInterval);
      this.activeCallPollingInterval = null;
    }
    if (this.peerConnection) {
      this.peerConnection.close();
      this.peerConnection = null;
    }
    if (this.localStream) {
      this.localStream.getTracks().forEach(t => t.stop());
      this.localStream = null;
    }
    this.activeCallId = null;
    this.callUnsubscribers.forEach(unsub => unsub());
    this.callUnsubscribers = [];
    this.hasProcessedAnswer = false;
    this.hasProcessedOffer = false;
    this.lastProcessedAnswerSdp = null;
    this.didIRequestVideoUpgrade = false;
    this.isVideoUpgradeRequested = false;
    this.isUpgradingVideo = false;
    this.pendingOffer = null;
    this.onVideoUpgradeFailed = null;
    if (this.onCallStateChange) this.onCallStateChange(null);
  }

  cleanupSilentForGlare() {
    callSounds.stopRingbackTone();
    if (this.qualityMonitorInterval) {
      clearInterval(this.qualityMonitorInterval);
      this.qualityMonitorInterval = null;
    }
    if (this.activeCallPollingInterval) {
      clearInterval(this.activeCallPollingInterval);
      this.activeCallPollingInterval = null;
    }
    if (this.peerConnection) {
      try { this.peerConnection.close(); } catch (_) {}
      this.peerConnection = null;
    }
    if (this.localStream) {
      this.localStream.getTracks().forEach(t => t.stop());
      this.localStream = null;
    }
    this.activeCallId = null;
    this.callUnsubscribers.forEach(unsub => { try { unsub(); } catch (_) {} });
    this.callUnsubscribers = [];
    this.hasProcessedAnswer = false;
    this.hasProcessedOffer = false;
    this.lastProcessedAnswerSdp = null;
  }

  preferOpusAndEnableFec(sdp) {
    if (!sdp || typeof sdp !== 'string') return sdp;
    try {
      const lines = sdp.split(/\r?\n/);
      let opusPt = null;
      for (const line of lines) {
        if (line.toLowerCase().includes('opus/48000') && line.startsWith('a=rtpmap:')) {
          opusPt = line.substring('a=rtpmap:'.length).split(' ')[0]?.trim();
          break;
        }
      }
      if (!opusPt) return sdp;
      const fmtpPrefix = `a=fmtp:${opusPt} `;
      let foundFmtp = false;
      const out = [];
      for (const line of lines) {
        if (line.startsWith('m=audio ')) {
          const parts = line.trim().split(/\s+/);
          if (parts.length > 4 && parts.slice(3).includes(opusPt)) {
            const header = parts.slice(0, 3);
            const payloads = [opusPt, ...parts.slice(3).filter(p => p !== opusPt)];
            out.push([...header, ...payloads].join(' '));
          } else {
            out.push(line);
          }
        } else if (line.startsWith(fmtpPrefix)) {
          foundFmtp = true;
          const existing = line.substring(fmtpPrefix.length)
            .split(';')
            .map(s => s.trim())
            .filter(s => s && !['useinbandfec=', 'packetlossperc=', 'usedtx=', 'maxaveragebitrate=', 'maxplaybackrate=', 'sprop-maxcapturerate=', 'stereo=', 'ptime=', 'minptime=', 'maxptime='].some(k => s.startsWith(k)));
          existing.push('minptime=20', 'ptime=20', 'maxptime=60', 'useinbandfec=1', 'packetlossperc=15', 'usedtx=0', 'maxaveragebitrate=64000', 'maxplaybackrate=48000', 'sprop-maxcapturerate=48000', 'stereo=0');
          out.push(fmtpPrefix + existing.join(';'));
        } else {
          out.push(line);
        }
      }
      if (!foundFmtp) return sdp;
      return out.join('\r\n');
    } catch (_) {
      return sdp;
    }
  }

  ingestCompactCandidates(compactList) {
    if (!Array.isArray(compactList) || !this.peerConnection) return;
    if (!this.processedCandidateSet) this.processedCandidateSet = new Set();
    for (const raw of compactList) {
      if (!raw || typeof raw !== 'string' || this.processedCandidateSet.has(raw)) continue;
      const parts = raw.split('|');
      if (parts.length >= 3) {
        this.processedCandidateSet.add(raw);
        const sdpMid = parts[0] || '0';
        const sdpMLineIndex = parseInt(parts[1], 10) || 0;
        const candidateStr = parts.slice(2).join('|');
        try {
          this.peerConnection.addIceCandidate(new RTCIceCandidate({
            sdpMid,
            sdpMLineIndex,
            candidate: candidateStr
          })).catch(() => {});
        } catch (_) {}
      }
    }
  }

  async processOfferObj(offerObj) {
    if (!this.activeCallId || !this.peerConnection) return;
    try {
      await this.peerConnection.setRemoteDescription(new RTCSessionDescription(offerObj));
      const rawAnswer = await this.peerConnection.createAnswer();
      const answerDescription = { type: rawAnswer.type, sdp: this.preferOpusAndEnableFec(rawAnswer.sdp) };
      await this.peerConnection.setLocalDescription(answerDescription);
      const callDoc = doc(db, 'calls', this.activeCallId);
      await updateDoc(callDoc, {
        answer: { type: answerDescription.type, sdp: answerDescription.sdp },
        answerSdp: answerDescription.sdp
      });
    } catch (e) {
      console.error("Error processing offer obj:", e);
    }
  }

  listenToActiveCall(callDoc, isCaller = true) {
    const unsubStatus = onSnapshot(callDoc, (snapshot) => {
      const data = snapshot.data();
      if (!data) return;

      if (this.onCallStateChange) this.onCallStateChange({ id: snapshot.id, ...data });

      // Video Upgrade Logic
      if (data.videoUpgradeStatus === 'REQUESTED') {
        if (!this.didIRequestVideoUpgrade && data.callType === 'AUDIO' && !this.isVideoUpgradeRequested) {
          this.isVideoUpgradeRequested = true;
          if (this.onVideoUpgradeRequested) this.onVideoUpgradeRequested();
        }
      } else {
        this.isVideoUpgradeRequested = false;
        if (!data.videoUpgradeStatus) this.didIRequestVideoUpgrade = false;
      }

      if (data.videoUpgradeStatus === 'ACCEPTED' && data.callType === 'AUDIO' && !this.isUpgradingVideo) {
        this.executeVideoUpgrade(isCaller);
      }

      if (data.videoUpgradeStatus === 'DECLINED') {
        if (this.didIRequestVideoUpgrade) {
          if (this.onVideoUpgradeDeclined) this.onVideoUpgradeDeclined();
          updateDoc(callDoc, { videoUpgradeStatus: null }).catch(() => {});
          this.didIRequestVideoUpgrade = false;
        }
      }

      // If call is in AUDIO mode (either after a declined upgrade or after either party switched back to Audio), release local camera
      if (data.callType === 'AUDIO') {
        this.activeCallType = 'AUDIO';
        if (this.localStream) {
          const videoTracks = this.localStream.getVideoTracks();
          if (videoTracks.length > 0) {
            videoTracks.forEach(t => {
              t.stop();
              this.localStream.removeTrack(t);
            });
            const senders = this.peerConnection?.getSenders() || [];
            const videoSender = senders.find(s => s.track && s.track.kind === 'video');
            if (videoSender) {
              try { videoSender.replaceTrack(null); } catch (_) {}
            }
            if (this.onLocalStream) this.onLocalStream(this.localStream);
          }
        }
      } else if (data.callType === 'VIDEO') {
        this.activeCallType = 'VIDEO';
      }

      const answerObj = data.answer || (data.answerSdp ? { type: 'answer', sdp: data.answerSdp } : null);
      const preAnswerObj = !answerObj && data.preAnswerSdp ? { type: 'answer', sdp: data.preAnswerSdp } : null;

      if (isCaller && !this.hasProcessedAnswer && preAnswerObj && data.status !== 'ANSWERED') {
        this.hasProcessedAnswer = true;
        this.lastProcessedAnswerSdp = preAnswerObj.sdp;
        console.log("[WebRtcEngine] ⚡ Early ICE Tunnel: Applying callee preAnswerSdp during RINGING");
        this.peerConnection.setRemoteDescription(new RTCSessionDescription(preAnswerObj))
          .catch(err => {
            console.warn("[WebRtcEngine] Early preAnswerSdp failed:", err);
            this.hasProcessedAnswer = false;
          });
        if (this.remoteStream) {
          this.remoteStream.getAudioTracks().forEach(t => { t.enabled = false; });
        }
      }

      if (isCaller && !this.hasProcessedAnswer && answerObj) {
        this.hasProcessedAnswer = true;
        this.lastProcessedAnswerSdp = answerObj.sdp;
        callSounds.stopRingbackTone();
        this.peerConnection.setRemoteDescription(new RTCSessionDescription(answerObj));
        if (this.remoteStream) {
          this.remoteStream.getAudioTracks().forEach(t => { t.enabled = true; });
        }
      }

      // Handle renegotiated answer if caller (prevent race condition with old audio answer)
      if (isCaller && this.hasProcessedAnswer && answerObj && this.peerConnection.signalingState === 'have-local-offer') {
        if (answerObj.sdp !== this.lastProcessedAnswerSdp) {
          this.lastProcessedAnswerSdp = answerObj.sdp;
          console.log("[WebRtcEngine] Applying renegotiated answer SDP for video upgrade");
          this.peerConnection.setRemoteDescription(new RTCSessionDescription(answerObj))
            .catch(err => console.error("[WebRtcEngine] Error applying renegotiated remote answer:", err));
        }
      }

      // Handle renegotiated offer if callee
      const offerObj = data.offer || (data.offerSdp ? { type: 'offer', sdp: data.offerSdp } : null);
      if (!isCaller && this.hasProcessedOffer && offerObj && this.peerConnection.signalingState === 'stable' && offerObj.sdp !== this.peerConnection.currentRemoteDescription?.sdp) {
        if (this.isUpgradingVideo) {
          this.pendingOffer = offerObj;
        } else {
          this.processOfferObj(offerObj);
        }
      }

      // ICE Restart Requested by Peer (e.g., Android callee switched networks mid-call)
      if (isCaller && data.iceRestartRequested && data.iceRestartRequested > (this.lastProcessedIceRestartTs || 0)) {
        this.lastProcessedIceRestartTs = data.iceRestartRequested;
        console.log("[WebRtcEngine] Peer requested ICE restart — initiating IceRestart as Web caller");
        this.triggerCallerIceRestart(snapshot.id);
      }

      if (isCaller && data.status === 'RINGING') {
        this.callStatus = 'RINGING';
        callSounds.onCallRinging(data.callerTuneAudioBase64, data.callerTuneUrl, data.callerTuneStartMs || 0);
      }
      if (isCaller && (data.status === 'ANSWERED' || answerObj)) {
        this.callStatus = 'ANSWERED';
        callSounds.stopRingbackTone();
        if (this.remoteStream) {
          this.remoteStream.getAudioTracks().forEach(t => { t.enabled = true; });
        }
      }

      // Fast direct candidate ingestion from main Call document (syncs Android REST PATCH TURN candidates)
      const remoteMainCandidates = isCaller ? data.calleeCandidates : data.callerCandidates;
      if (Array.isArray(remoteMainCandidates) && remoteMainCandidates.length > 0 && this.peerConnection?.currentRemoteDescription) {
        this.ingestCompactCandidates(remoteMainCandidates);
      }

      // Hold state audio synchronization
      const remoteHold = data.isHold === true || data.isOnHold === true || data.onHold === true;
      if (remoteHold !== this.isOnHold) {
        this.isOnHold = remoteHold;
        if (remoteHold) {
          callSounds.playHoldTone();
        } else {
          callSounds.playUnholdTone();
        }
      }
      if (this.onCallStateChange && data.status !== 'ENDED' && data.status !== 'DECLINED' && data.status !== 'MISSED') {
        this.onCallStateChange({ id: snapshot.id, ...data, isHold: remoteHold });
      }

      if (data.status === 'ENDED' || data.status === 'DECLINED' || data.status === 'MISSED') {
        callSounds.stopRingbackTone();
        callSounds.playCallEndedTone();
        this.cleanup();
        if (this.onCallStateChange) this.onCallStateChange({ id: snapshot.id, status: data.status });
      }
    });

    // Active 350ms rapid server polling watchdog for callers while in CALLING or RINGING
    if (this.activeCallPollingInterval) {
      clearInterval(this.activeCallPollingInterval);
      this.activeCallPollingInterval = null;
    }
    if (isCaller) {
      this.activeCallPollingInterval = setInterval(async () => {
        if (!this.activeCallId) {
          clearInterval(this.activeCallPollingInterval);
          this.activeCallPollingInterval = null;
          return;
        }
        try {
          const snap = await getDoc(callDoc);
          if (snap.exists()) {
            const d = snap.data();
            if (d && !this.hasProcessedAnswer && d.preAnswerSdp && d.status !== 'ANSWERED') {
              const preAnswerObj = { type: 'answer', sdp: d.preAnswerSdp };
              this.hasProcessedAnswer = true;
              this.lastProcessedAnswerSdp = preAnswerObj.sdp;
              await this.peerConnection.setRemoteDescription(new RTCSessionDescription(preAnswerObj))
                .catch(err => {
                  console.warn("Error setting preAnswerSdp from poll:", err);
                  this.hasProcessedAnswer = false;
                });
              if (Array.isArray(d.calleeCandidates) && d.calleeCandidates.length > 0) {
                this.ingestCompactCandidates(d.calleeCandidates);
              }
              if (this.remoteStream) {
                this.remoteStream.getAudioTracks().forEach(t => { t.enabled = false; });
              }
            }
            if (d && (d.status === 'ANSWERED' || d.answerSdp)) {
              if (!this.hasProcessedAnswer && (d.answer || d.answerSdp)) {
                const answerObj = d.answer || { type: 'answer', sdp: d.answerSdp };
                this.hasProcessedAnswer = true;
                this.lastProcessedAnswerSdp = answerObj.sdp;
                callSounds.stopRingbackTone();
                await this.peerConnection.setRemoteDescription(new RTCSessionDescription(answerObj))
                  .catch(err => console.error("Error setting remote answer from poll:", err));
                if (Array.isArray(d.calleeCandidates) && d.calleeCandidates.length > 0) {
                  this.ingestCompactCandidates(d.calleeCandidates);
                }
                if (this.remoteStream) {
                  this.remoteStream.getAudioTracks().forEach(t => { t.enabled = true; });
                }
              }
              if (d.status === 'ANSWERED' || d.answerSdp) {
                this.callStatus = 'ANSWERED';
                callSounds.stopRingbackTone();
                if (this.remoteStream) {
                  this.remoteStream.getAudioTracks().forEach(t => { t.enabled = true; });
                }
                if (this.onCallStateChange) {
                  this.onCallStateChange({ id: snap.id, ...d, status: 'ANSWERED' });
                }
                if (this.hasProcessedAnswer) {
                  clearInterval(this.activeCallPollingInterval);
                  this.activeCallPollingInterval = null;
                }
              }
            }
          }
        } catch (err) {
          console.warn("Active call poll error:", err);
        }
      }, 350);
    }

    const targetType = isCaller ? 'answerCandidate' : 'offerCandidate';
    const qCandidates = query(collection(callDoc, 'candidates'), where('type', '==', targetType));
    
    const unsubIce = onSnapshot(qCandidates, (snapshot) => {
      snapshot.docChanges().forEach(change => {
        if (change.type === 'added') {
          const data = change.doc.data();
          const candidate = new RTCIceCandidate({
            sdpMid: data.sdpMid,
            sdpMLineIndex: data.sdpMLineIndex,
            candidate: data.sdpCandidate
          });
          this.peerConnection.addIceCandidate(candidate);
        }
      });
    });

    this.callUnsubscribers.push(unsubStatus, unsubIce);
  }

  toggleMute(isMuted) {
    if (this.localStream) {
      this.localStream.getAudioTracks().forEach(t => t.enabled = !isMuted);
    }
  }

  toggleVideo(isVideoEnabled) {
    if (this.localStream) {
      this.localStream.getVideoTracks().forEach(t => t.enabled = isVideoEnabled);
    }
  }

  async toggleHold(shouldHold) {
    if (!this.activeCallId) return false;
    this.isCallHeld = shouldHold;

    // Mute/unmute local tracks
    if (this.localStream) {
      this.localStream.getAudioTracks().forEach(t => t.enabled = !shouldHold);
      this.localStream.getVideoTracks().forEach(t => t.enabled = !shouldHold);
    }

    if (shouldHold) {
      callSounds.playHoldTone();
    } else {
      callSounds.playUnholdTone();
    }

    try {
      await updateDoc(doc(db, 'calls', this.activeCallId), {
        isHold: shouldHold,
        isOnHold: shouldHold,
        heldBy: shouldHold ? (this.currentUser?.phoneNumber || 'User') : null,
        holdUpdatedAt: serverTimestamp()
      });
      return true;
    } catch (e) {
      console.warn("Failed to update call hold in Firestore:", e);
      return false;
    }
  }

  sendDtmf(digit) {
    callSounds.playDtmfTone(digit);
    if (!this.peerConnection) return;
    try {
      const senders = this.peerConnection.getSenders();
      const audioSender = senders.find(s => s.track && s.track.kind === 'audio');
      if (audioSender && audioSender.dtmf) {
        audioSender.dtmf.insertDTMF(digit, 160, 70);
      }
    } catch (e) {
      console.warn("DTMF tone sending via peerConnection failed:", e);
    }
  }

  async switchCamera() {
    if (!this.localStream || !this.peerConnection) return;
    
    try {
      this.isFrontCamera = !this.isFrontCamera;
      const newStream = await navigator.mediaDevices.getUserMedia({
        video: { facingMode: this.isFrontCamera ? 'user' : 'environment' }
      });
      const newVideoTrack = newStream.getVideoTracks()[0];
      
      // Find old track
      const oldVideoTrack = this.localStream.getVideoTracks()[0];
      
      // Replace in local stream
      if (oldVideoTrack) {
        this.localStream.removeTrack(oldVideoTrack);
        oldVideoTrack.stop(); // release camera hardware
      }
      this.localStream.addTrack(newVideoTrack);
      
      // Update UI
      if (this.onLocalStream) {
        this.onLocalStream(this.localStream);
      }
      
      // Replace in peer connection
      const sender = this.peerConnection.getSenders().find(s => s.track && s.track.kind === 'video');
      if (sender) {
        await sender.replaceTrack(newVideoTrack);
      }
    } catch (e) {
      console.error("Failed to switch camera:", e);
      // Revert if failed
      this.isFrontCamera = !this.isFrontCamera;
    }
  }

  async requestVideoUpgrade() {
    if (!this.activeCallId) return;
    this.didIRequestVideoUpgrade = true;
    await updateDoc(doc(db, 'calls', this.activeCallId), {
      videoUpgradeStatus: 'REQUESTED',
      videoUpgradeRequestedBy: this.currentUser?.phoneNumber || ""
    });
  }

  async acceptVideoUpgrade() {
    if (!this.activeCallId) return;
    this.isVideoUpgradeRequested = false;
    await updateDoc(doc(db, 'calls', this.activeCallId), {
      videoUpgradeStatus: 'ACCEPTED'
    });
  }

  async declineVideoUpgrade() {
    if (!this.activeCallId) return;
    this.isVideoUpgradeRequested = false;
    await updateDoc(doc(db, 'calls', this.activeCallId), {
      videoUpgradeStatus: 'DECLINED'
    });
  }

  async revertToAudioCall() {
    if (!this.activeCallId) return;
    this.didIRequestVideoUpgrade = false;
    this.isVideoUpgradeRequested = false;
    this.activeCallType = 'AUDIO';
    if (this.localStream) {
      const videoTracks = this.localStream.getVideoTracks();
      videoTracks.forEach(t => {
        t.stop();
        this.localStream.removeTrack(t);
      });
      const senders = this.peerConnection?.getSenders() || [];
      const videoSender = senders.find(s => s.track && s.track.kind === 'video');
      if (videoSender) {
        try { await videoSender.replaceTrack(null); } catch (_) {}
      }
      if (this.onLocalStream) this.onLocalStream(this.localStream);
    }
    await updateDoc(doc(db, 'calls', this.activeCallId), {
      callType: 'AUDIO',
      videoUpgradeStatus: null
    }).catch(() => {});
  }

  async setAudioVideoCallMode(enableVideo) {
    if (!this.activeCallId) return;
    if (enableVideo) {
      if (this.activeCallType !== 'VIDEO' && !this.didIRequestVideoUpgrade) {
        await this.requestVideoUpgrade();
      } else if (this.activeCallType === 'VIDEO') {
        this.toggleVideo(true);
      }
    } else {
      if (this.activeCallType === 'VIDEO' || this.didIRequestVideoUpgrade) {
        await this.revertToAudioCall();
      }
    }
  }

  async executeVideoUpgrade(isCaller) {
    if (!this.activeCallId || !this.peerConnection || this.isUpgradingVideo) return;

    this.isUpgradingVideo = true;
    try {
      // 1. Acquire video track (video ONLY, never re-request audio as audio is already live)
      let stream = null;
      try {
        stream = await navigator.mediaDevices.getUserMedia({ 
          video: { facingMode: this.isFrontCamera ? 'user' : 'environment' }
        });
      } catch (err1) {
        console.warn("[WebRtcEngine] Specific facingMode failed, falling back to default camera:", err1);
        try {
          stream = await navigator.mediaDevices.getUserMedia({ video: true });
        } catch (err2) {
          console.error("[WebRtcEngine] No camera device found or permission denied:", err2);
          throw err2;
        }
      }

      const videoTrack = stream.getVideoTracks()[0];
      if (!videoTrack) {
        throw new Error("No video track produced by camera device");
      }
      
      // Update local stream
      this.localStream.addTrack(videoTrack);
      if (this.onLocalStream) this.onLocalStream(this.localStream);

      // Add track to peer connection
      const senders = this.peerConnection.getSenders();
      const videoSender = senders.find(s => s.track && s.track.kind === 'video');
      
      if (videoSender) {
        videoSender.replaceTrack(videoTrack);
      } else {
        this.peerConnection.addTrack(videoTrack, this.localStream);
      }

      // Update callType to VIDEO
      await updateDoc(doc(db, 'calls', this.activeCallId), {
        callType: 'VIDEO'
      });

      // If caller, we renegotiate SDP by creating a new offer
      if (isCaller) {
        // Record current answer SDP so listener won't apply stale audio answer
        const callSnap = await getDoc(doc(db, 'calls', this.activeCallId));
        const callData = callSnap.data();
        if (callData?.answerSdp) {
          this.lastProcessedAnswerSdp = callData.answerSdp;
        }

        const rawOffer = await this.peerConnection.createOffer();
        const offerDescription = { type: rawOffer.type, sdp: this.preferOpusAndEnableFec(rawOffer.sdp) };
        await this.peerConnection.setLocalDescription(offerDescription);
        
        await updateDoc(doc(db, 'calls', this.activeCallId), {
          offer: { type: offerDescription.type, sdp: offerDescription.sdp },
          offerSdp: offerDescription.sdp,
          callType: 'VIDEO',
          videoUpgradeStatus: null // reset
        });
        if (this.activePeerTarget) {
          this.triggerPushNotification(this.activePeerTarget, 'VIDEO', this.activeCallId, 'call_offer', {
            offerSdp: offerDescription.sdp
          });
        }
      } else {
        // If callee, wait for the new offer, setRemoteDescription, createAnswer
        // This is handled in listenToActiveCall where it checks offerSdp change
        await updateDoc(doc(db, 'calls', this.activeCallId), {
          callType: 'VIDEO',
          videoUpgradeStatus: null
        });
      }
    } catch (e) {
      console.error("[WebRtcEngine] Failed to upgrade to video:", e);
      // Revert Firestore status so remote Android peer is NOT stuck in "Connecting..."
      if (this.activeCallId) {
        try {
          await updateDoc(doc(db, 'calls', this.activeCallId), {
            videoUpgradeStatus: 'DECLINED',
            callType: 'AUDIO'
          });
        } catch (err) {
          console.error("[WebRtcEngine] Failed to reset videoUpgradeStatus on error:", err);
        }
      }
      if (this.onVideoUpgradeFailed) {
        this.onVideoUpgradeFailed(e?.message || "Camera not detected");
      }
    } finally {
      this.isUpgradingVideo = false;
      if (this.pendingOffer) {
        this.processOfferObj(this.pendingOffer);
        this.pendingOffer = null;
      }
    }
  }
}

export const webRtcEngine = new WebRtcEngine();
