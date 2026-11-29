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

const servers = {
  iceServers: [
    { urls: ['stun:stun.l.google.com:19302'] },
    { urls: ['stun:stun.cloudflare.com:3478'] },
    {
      urls: [
        'turn:a.relay.metered.ca:80',
        'turn:a.relay.metered.ca:443?transport=tcp'
      ],
      username: 'openrelayproject',
      credential: 'openrelayproject'
    }
  ],
  iceCandidatePoolSize: 2,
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
      navigator.serviceWorker.addEventListener('message', (event) => {
        if (event.data?.type === 'CALL_ANSWERED') {
          console.log("⚡ CALL_ANSWERED message received from ServiceWorker for call:", event.data.callId);
          callSounds.stopRingbackTone();
          if (this.remoteStream) {
            this.remoteStream.getAudioTracks().forEach(t => { t.enabled = true; });
          }
          if (this.onCallStateChange) {
            this.onCallStateChange({ id: event.data.callId, status: 'ANSWERED' });
          }
        }
      });
    }
  }

  async fetchIceServers() {
    try {
      const res = await fetch("https://lks-dialer-call-notifier.subhojit.workers.dev/turn-credentials", {
        headers: { "X-Worker-Secret": "LKS_DIALER_EsA2u7uNJMiE0ZhbtRUnzs7tkZPe4WvJ" }
      });
      if (res.ok) {
        const data = await res.json();
        if (data.iceServers && data.iceServers.length > 0) {
          const cfExtras = [
            "turn:turn.cloudflare.com:3478?transport=udp",
            "turn:turn.cloudflare.com:80?transport=udp",
            "turn:turn.cloudflare.com:3478?transport=tcp",
            "turn:turn.cloudflare.com:80?transport=tcp",
            "turns:turn.cloudflare.com:5349?transport=tcp",
            "turns:turn.cloudflare.com:443?transport=tcp"
          ];
          const enriched = data.iceServers.map(s => {
            const rawUrls = Array.isArray(s.urls) ? [...s.urls] : (s.urls ? [s.urls] : []);
            if (s.username && s.credential && rawUrls.some(u => String(u).toLowerCase().includes("turn.cloudflare.com"))) {
              for (const extra of cfExtras) {
                if (!rawUrls.some(u => String(u).toLowerCase() === extra.toLowerCase())) {
                  rawUrls.push(extra);
                }
              }
            }
            return { ...s, urls: rawUrls };
          });
          this.iceServers = { iceServers: enriched, iceCandidatePoolSize: 10 };
          console.log("✅ Web dynamic TURN servers loaded from Worker:", enriched.length);
        }
      }
    } catch (e) {
      console.warn("Failed to fetch dynamic TURN from worker, using defaults:", e);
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
      echoCancellation: true,
      noiseSuppression: true,
      autoGainControl: true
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

    this.peerConnection.ontrack = (event) => {
      if (event.streams && event.streams[0]) {
        event.streams[0].getTracks().forEach((track) => {
          track.enabled = true;
          if (!this.remoteStream.getTracks().some(t => t.id === track.id)) {
            this.remoteStream.addTrack(track);
          }
        });
      } else if (event.track) {
        event.track.enabled = true;
        if (!this.remoteStream.getTracks().some(t => t.id === event.track.id)) {
          this.remoteStream.addTrack(event.track);
        }
      }
      if (this.onRemoteStream) {
        this.onRemoteStream(this.remoteStream);
      }
    };

    this.peerConnection.oniceconnectionstatechange = async () => {
      if (this.peerConnection.iceConnectionState === 'disconnected' || this.peerConnection.iceConnectionState === 'failed') {
        if (this.onCallStateChange) this.onCallStateChange({ status: "Reconnecting..." });
        
        if (isCaller && this.activeCallId) {
          try {
            this.peerConnection.restartIce();
            const rawOffer = await this.peerConnection.createOffer({ iceRestart: true });
            const offerDescription = { type: rawOffer.type, sdp: this.preferOpusAndEnableFec(rawOffer.sdp) };
            await this.peerConnection.setLocalDescription(offerDescription);
            await updateDoc(doc(db, 'calls', this.activeCallId), {
              offer: { type: offerDescription.type, sdp: offerDescription.sdp },
              offerSdp: offerDescription.sdp
            });
          } catch (e) {
            console.error("ICE Restart failed:", e);
          }
        }
      } else if (this.peerConnection.iceConnectionState === 'connected') {
        if (this.onCallStateChange) this.onCallStateChange({ status: "ANSWERED" });
      }
    };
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

    const cleanPhone = phoneNumber.replace(/[^0-9]/g, '');
    const userRef = doc(db, 'users', phoneNumber);
    const userSnap = await getDoc(userRef);
    const now = Date.now();
    const userData = {
      phoneNumber,
      displayName,
      registeredDeviceId: linkedSessionId ? `web-session-${linkedSessionId}` : 'web-device-' + Math.random().toString(36).substring(7),
      isOnline: true,
      online: true,
      lastSeen: now,
      ...(profilePictureUrl && { profilePictureUrl }),
      ...(statusMessage && { statusMessage }),
      ...(linkedSessionId && { linkedSessionId }),
      ...(webToken && { webToken }),
      ...(publicKey && { publicKey })
    };
    
    if (userSnap.exists()) {
      await updateDoc(userRef, { 
        registeredDeviceId: userData.registeredDeviceId,
        isOnline: true,
        online: true,
        lastSeen: now,
        ...(profilePictureUrl && { profilePictureUrl }),
        ...(statusMessage && { statusMessage }),
        ...(webToken && { webToken }),
        ...(publicKey && { publicKey })
      });
      // Merge existing data back into currentUser so we don't lose profilePictureUrl or blockedNumbers
      const existingData = userSnap.data();
      this.setCurrentUser({ 
        ...existingData, 
        ...userData,
        blockedNumbers: existingData.blockedNumbers || [] 
      });
    } else {
      userData.blockedNumbers = [];
      await setDoc(userRef, userData);
      this.setCurrentUser(userData);
    }

    // Also persist webToken and publicKey on clean phone variation so lookup from Android or Web never misses
    if (cleanPhone && cleanPhone !== phoneNumber) {
      try {
        await setDoc(doc(db, 'users', cleanPhone), { 
          ...(webToken && { webToken }),
          ...(publicKey && { publicKey }),
          phoneNumber: cleanPhone,
          displayName,
          registeredDeviceId: userData.registeredDeviceId,
          isOnline: true,
          online: true,
          lastSeen: now
        }, { merge: true });
      } catch {}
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
    const callDoc = doc(db, 'calls', this.activeCallId);
    
    this.processedCandidateSet = new Set();
    const pendingCallerCands = [];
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
        pendingCallerCands.push(compact);
        updateDoc(callDoc, { callerCandidates: arrayUnion(compact) }).catch(() => {});
      }
    };

    const rawOffer = await this.peerConnection.createOffer();
    const offerDescription = { type: rawOffer.type, sdp: this.preferOpusAndEnableFec(rawOffer.sdp) };
    await this.peerConnection.setLocalDescription(offerDescription);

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
      callerFcmToken: this.currentUser?.fcmToken || "",
      callerWebToken: this.currentUser?.webToken || "",
      calleeFcmToken: callee.fcmToken || "",
      calleeWebToken: callee.webToken || "",
      createdAt: Date.now(),
      timestamp: serverTimestamp() // Keeping this just in case, but Android uses createdAt
    };

    await setDoc(callDoc, callData);
    
    // Play connecting tone ("tuk... tuk...") and pre-load callee's caller tune in background
    callSounds.startConnectingTone();
    callSounds.prepareCallerTune(callee.callerTuneAudioBase64, callee.callerTuneUrl, callee.callerTuneStartMs || 0);

    // Trigger Push Notification via Cloudflare Worker
    this.triggerPushNotification(callee, callType, this.activeCallId);

    // Fallback RINGING after 3500ms so caller sees feedback if FCM is delayed
    const _optimisticCallId = this.activeCallId;
    setTimeout(() => {
      if (this.callStatus === 'CALLING' && this.activeCallId === _optimisticCallId) {
        console.log('[WebRtcEngine] Fallback RINGING: Callee acknowledgment delayed, switching to RINGING');
        updateDoc(callDoc, { status: 'RINGING' }).catch(() => {});
        if (this.onCallStateChange) this.onCallStateChange({ status: 'RINGING', connectionStatusText: 'Ringing...' });
        this.callStatus = 'RINGING';
        callSounds.onCallRinging(callee.callerTuneAudioBase64, callee.callerTuneUrl, callee.callerTuneStartMs || 0);
      }
    }, 3500);

    // Listen for Answer and ICE candidates
    this.listenToActiveCall(callDoc, true);

    return this.activeCallId;
  }

  async triggerPushNotification(callee, callType, callId, notificationType = "incoming_call") {
    try {
      const url = "https://lks-dialer-call-notifier.subhojit.workers.dev/call";
      await fetch(url, {
        method: "POST",
        headers: { "Content-Type": "application/json", "X-Worker-Secret": "LKS_DIALER_EsA2u7uNJMiE0ZhbtRUnzs7tkZPe4WvJ" },
        body: JSON.stringify({ 
          token: callee.fcmToken || null, // Android FCM Token
          webToken: callee.webToken || null, // Web FCM Token
          callType, 
          callId, 
          callerName: this.currentUser?.displayName || "Unknown",
          callerNumber: this.currentUser?.phoneNumber || "",
          callerProfilePic: this.currentUser?.profilePictureUrl || "",
          type: notificationType
        })
      });
    } catch (e) {
      console.error("Failed to send push notification:", e);
    }
  }

  listenForIncomingCalls() {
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
    
    onSnapshot(q, (snapshot) => {
      snapshot.docChanges().forEach(change => {
        if (change.type === 'added' || change.type === 'modified') {
          const data = change.doc.data();
          // Check if caller is blocked
          if (data.callerNumber && this.isNumberBlocked(data.callerNumber)) {
            console.log("Incoming call auto-declined by Blocklist from:", data.callerNumber);
            updateDoc(change.doc.ref, { status: 'DECLINED', endedAt: Date.now() }).catch(() => {});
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
          }
          if (this.onCallStateChange) this.onCallStateChange({ id: change.doc.id, ...data });
        } else if (change.type === 'removed') {
          // Call doc fell out of CALLING/RINGING query (status changed) → call was ended by caller
          console.log('[WebRtcEngine] Call removed from incoming query (caller ended):', change.doc.id);
          callSounds.stopRingbackTone();
          if (this.onCallStateChange) this.onCallStateChange({ id: change.doc.id, status: 'REMOVED' });
        }
      });
    });
  }

  async acceptCall(callId, offer, callType) {
    this.activeCallId = callId;
    callSounds.stopRingbackTone();
    const callDoc = doc(db, 'calls', callId);

    // Immediately mark status as ANSWERED in Firestore so caller screen switches to Speak Mode immediately (<100ms)
    updateDoc(callDoc, {
      status: "ANSWERED",
      answeredAt: Date.now()
    }).catch(e => console.warn("Initial answered status update:", e));

    // Send instant FCM answer push notification to caller (<200ms)
    (async () => {
      try {
        const snap = await getDoc(callDoc);
        const data = snap.data();
        if (data && data.callerNumber) {
          const targetUser = {
            phoneNumber: data.callerNumber,
            fcmToken: data.callerFcmToken || "",
            webToken: data.callerWebToken || ""
          };
          if (!targetUser.fcmToken && !targetUser.webToken) {
            const callerUser = await this.lookupUser(data.callerNumber);
            if (callerUser) {
              targetUser.fcmToken = callerUser.fcmToken || "";
              targetUser.webToken = callerUser.webToken || "";
            }
          }
          if (targetUser.fcmToken || targetUser.webToken) {
            this.triggerPushNotification(targetUser, callType, callId, 'call_answered');
          }
        }
      } catch (e) {
        console.warn("Failed to send call_answered push from web:", e);
      }
    })();

    let offerObj = offer;
    if (!offerObj) {
      for (let attempt = 0; attempt < 12; attempt++) {
        const snap = await getDoc(callDoc);
        const data = snap.data();
        if (data && data.offerSdp) {
          offerObj = { type: 'offer', sdp: data.offerSdp };
          break;
        }
        await new Promise(r => setTimeout(r, 250));
      }
    }
    
    await this.setupLocalStream(callType);
    this.createPeerConnection();

    this.processedCandidateSet = new Set();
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
        updateDoc(callDoc, { calleeCandidates: arrayUnion(compact) }).catch(() => {});
      }
    };

    if (offerObj) {
      await this.peerConnection.setRemoteDescription(new RTCSessionDescription(offerObj));
      this.hasProcessedOffer = true;
    } else {
      console.error("No valid offer found to accept the call!");
      return;
    }
    const rawAnswer = await this.peerConnection.createAnswer();
    const answerDescription = { type: rawAnswer.type, sdp: this.preferOpusAndEnableFec(rawAnswer.sdp) };
    await this.peerConnection.setLocalDescription(answerDescription);

    await updateDoc(callDoc, {
      answer: { type: answerDescription.type, sdp: answerDescription.sdp },
      answerSdp: answerDescription.sdp,
      status: "ANSWERED",
      answeredAt: Date.now()
    });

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

      // Background push notification
      (async () => {
        try {
          const callSnap = await getDoc(callDocRef);
          const callData = callSnap.data();
          if (callData?.calleeNumber) {
            const calleeNum = callData.calleeNumber;
            const cachedUser = this.userCache?.[calleeNum];
            if (cachedUser) {
              this.triggerPushNotification(cachedUser, callData.callType, callId, 'cancel_call');
              if (isUnanswered) {
                this.triggerPushNotification(cachedUser, callData.callType, callId, 'missed_call');
              }
            } else {
              const variations = [calleeNum];
              const clean = calleeNum.replace(/[^0-9]/g, '');
              if (clean) {
                variations.push(clean);
                if (clean.length > 10) variations.push(clean.slice(-10));
                if (!calleeNum.startsWith('+')) variations.push('+' + calleeNum);
              }
              const distinctVariations = Array.from(new Set(variations)).slice(0, 10);
              const userQ = query(collection(db, 'users'), where('phoneNumber', 'in', distinctVariations));
              const userSnap = await getDocs(userQ);
              if (!userSnap.empty) {
                const calleeData = userSnap.docs[0].data();
                if (!this.userCache) this.userCache = {};
                this.userCache[calleeNum] = calleeData;
                this.triggerPushNotification(calleeData, callData.callType, callId, 'cancel_call');
                if (isUnanswered) {
                  this.triggerPushNotification(calleeData, callData.callType, callId, 'missed_call');
                }
              }
            }
          }
        } catch (e) {
          console.warn('Failed to send cancel/missed push:', e);
        }
      })();
    }
  }

  async declineCall(callId) {
    callSounds.stopRingbackTone();
    callSounds.playCallEndedTone();
    this.cleanup();
    if (callId) {
      updateDoc(doc(db, 'calls', callId), { status: 'DECLINED', endedAt: Date.now() }).catch(() => {});
    }
  }

  cleanup() {
    callSounds.resetAll();
    this.isOnHold = false;
    this.callStatus = 'IDLE';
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
            .filter(s => s && !['useinbandfec=', 'usedtx=', 'maxaveragebitrate=', 'maxplaybackrate=', 'sprop-maxcapturerate=', 'stereo=', 'ptime=', 'minptime=', 'maxptime='].some(k => s.startsWith(k)));
          existing.push('minptime=20', 'ptime=20', 'maxptime=40', 'useinbandfec=1', 'usedtx=0', 'maxaveragebitrate=64000', 'maxplaybackrate=48000', 'sprop-maxcapturerate=48000', 'stereo=0');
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
        // If local stream had acquired video, revert cleanly to audio
        if (data.callType === 'AUDIO' && this.localStream) {
          const videoTracks = this.localStream.getVideoTracks();
          videoTracks.forEach(t => {
            t.stop();
            this.localStream.removeTrack(t);
          });
          const senders = this.peerConnection?.getSenders() || [];
          const videoSender = senders.find(s => s.track && s.track.kind === 'video');
          if (videoSender) {
            try { this.peerConnection.removeTrack(videoSender); } catch (_) {}
          }
          if (this.onLocalStream) this.onLocalStream(this.localStream);
        }
      }

      const answerObj = data.answer || (data.answerSdp ? { type: 'answer', sdp: data.answerSdp } : null);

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

      if (isCaller && data.status === 'RINGING') {
        callSounds.onCallRinging(data.callerTuneAudioBase64, data.callerTuneUrl, data.callerTuneStartMs || 0);
      }
      if (isCaller && data.status === 'ANSWERED') {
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
            if (d && (d.status === 'ANSWERED' || d.answerSdp)) {
              if (!this.hasProcessedAnswer && (d.answer || d.answerSdp)) {
                const answerObj = d.answer || { type: 'answer', sdp: d.answerSdp };
                this.hasProcessedAnswer = true;
                this.lastProcessedAnswerSdp = answerObj.sdp;
                callSounds.stopRingbackTone();
                this.peerConnection.setRemoteDescription(new RTCSessionDescription(answerObj))
                  .catch(err => console.error("Error setting remote answer from poll:", err));
                if (this.remoteStream) {
                  this.remoteStream.getAudioTracks().forEach(t => { t.enabled = true; });
                }
              }
              if (d.status === 'ANSWERED') {
                callSounds.stopRingbackTone();
                if (this.remoteStream) {
                  this.remoteStream.getAudioTracks().forEach(t => { t.enabled = true; });
                }
              }
              if (this.hasProcessedAnswer) {
                clearInterval(this.activeCallPollingInterval);
                this.activeCallPollingInterval = null;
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
      videoUpgradeStatus: 'REQUESTED'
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

        const offerDescription = await this.peerConnection.createOffer();
        await this.peerConnection.setLocalDescription(offerDescription);
        
        await updateDoc(doc(db, 'calls', this.activeCallId), {
          offer: { type: offerDescription.type, sdp: offerDescription.sdp },
          offerSdp: offerDescription.sdp,
          callType: 'VIDEO',
          videoUpgradeStatus: null // reset
        });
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
