import React, { useEffect, useRef, useState, useCallback } from 'react';
import { 
  Mic, MicOff, Video, VideoOff, PhoneOff, SwitchCamera, 
  Headphones, Volume2, Check, X, Grid, Pause, Play, Sparkles, Music
} from 'lucide-react';
import { webRtcEngine } from '../lib/WebRtcEngine';
import { formatAvatarUrl } from '../lib/ImageUtils';

const DTMF_KEYS = [
  '1', '2', '3',
  '4', '5', '6',
  '7', '8', '9',
  '*', '0', '#'
];

export default function CallScreen({ callData, onEndCall }) {
  const localVideoRef = useRef(null);
  const remoteVideoRef = useRef(null);
  const [isMuted, setIsMuted] = useState(false);
  const [isVideoEnabled, setIsVideoEnabled] = useState(true);
  const [videoUpgradeRequested, setVideoUpgradeRequested] = useState(false);
  const [upgradeNotice, setUpgradeNotice] = useState("");
  const [audioOutputs, setAudioOutputs] = useState([]);
  const [selectedDeviceId, setSelectedDeviceId] = useState("");
  const [showDeviceModal, setShowDeviceModal] = useState(false);
  const [showDtmfKeypad, setShowDtmfKeypad] = useState(false);
  const [durationStr, setDurationStr] = useState("");
  const [isHeld, setIsHeld] = useState(false);
  const [isSwapped, setIsSwapped] = useState(false);
  const [callQuality, setCallQuality] = useState({
    bars: 4,
    rttMs: 0,
    lossPercent: 0,
    badge: callData.callType === 'VIDEO' ? 'HD Video' : 'HD Audio'
  });

  const isVideoCall = callData.callType === 'VIDEO';

  // Synchronize hold state from call data
  useEffect(() => {
    const callIsHold = Boolean(callData.isHold || callData.isOnHold || callData.onHold);
    setIsHeld(callIsHold);
  }, [callData.isHold, callData.isOnHold, callData.onHold]);

  useEffect(() => {
    let interval = null;
    if (callData.status === 'ANSWERED') {
      const startTime = callData.answeredAt || Date.now();
      const tick = () => {
        const diffInSeconds = Math.max(0, Math.floor((Date.now() - startTime) / 1000));
        const mins = Math.floor(diffInSeconds / 60).toString().padStart(2, '0');
        const secs = (diffInSeconds % 60).toString().padStart(2, '0');
        setDurationStr(`${mins}:${secs}`);
      };
      tick();
      interval = setInterval(tick, 1000);
    } else {
      setDurationStr("");
    }
    return () => {
      if (interval) clearInterval(interval);
    };
  }, [callData.status, callData.answeredAt]);

  const attachStreamsToRefs = useCallback(() => {
    const mainEl = remoteVideoRef.current;
    const pipEl = localVideoRef.current;
    if (!isVideoCall) {
      if (mainEl && webRtcEngine.remoteStream) {
        if (mainEl.srcObject !== webRtcEngine.remoteStream) {
          mainEl.srcObject = webRtcEngine.remoteStream;
        }
        mainEl.play?.().catch(() => {});
      }
      return;
    }
    const mainStream = isSwapped ? webRtcEngine.localStream : webRtcEngine.remoteStream;
    const pipStream = isSwapped ? webRtcEngine.remoteStream : webRtcEngine.localStream;
    if (mainEl && mainStream) {
      if (mainEl.srcObject !== mainStream) mainEl.srcObject = mainStream;
      mainEl.muted = isSwapped;
      mainEl.play?.().catch(() => {});
    }
    if (pipEl && pipStream) {
      if (pipEl.srcObject !== pipStream) pipEl.srcObject = pipStream;
      pipEl.muted = !isSwapped;
      pipEl.play?.().catch(() => {});
    }
  }, [isVideoCall, isSwapped]);

  const remoteVideoRefCb = useCallback((el) => {
    remoteVideoRef.current = el;
    attachStreamsToRefs();
  }, [attachStreamsToRefs]);

  const localVideoRefCb = useCallback((el) => {
    localVideoRef.current = el;
    attachStreamsToRefs();
  }, [attachStreamsToRefs]);

  useEffect(() => {
    attachStreamsToRefs();
  }, [attachStreamsToRefs]);

  useEffect(() => {
    webRtcEngine.onLocalStream = () => {
      attachStreamsToRefs();
    };
    webRtcEngine.onRemoteStream = () => {
      attachStreamsToRefs();
    };
    webRtcEngine.onCallQualityChange = (q) => {
      if (q) setCallQuality(q);
    };

    attachStreamsToRefs();

    webRtcEngine.onVideoUpgradeRequested = () => setVideoUpgradeRequested(true);
    webRtcEngine.onVideoUpgradeDeclined = () => {
      setUpgradeNotice("Video upgrade was declined by the other party.");
      setTimeout(() => setUpgradeNotice(""), 4500);
    };
    webRtcEngine.onVideoUpgradeFailed = () => {
      setUpgradeNotice("📷 Camera not detected or permission denied. Continued as audio call.");
      setTimeout(() => setUpgradeNotice(""), 5000);
    };

    return () => {
      webRtcEngine.onCallQualityChange = null;
      webRtcEngine.onVideoUpgradeRequested = null;
      webRtcEngine.onVideoUpgradeDeclined = null;
      webRtcEngine.onVideoUpgradeFailed = null;
    };
  }, [attachStreamsToRefs]);

  // Fetch and monitor audio output devices (Headphones, Bluetooth, Speakers)
  const refreshAudioOutputs = useCallback(async () => {
    try {
      if (!navigator.mediaDevices?.enumerateDevices) return;
      const devices = await navigator.mediaDevices.enumerateDevices();
      const outputs = devices.filter(d => d.kind === 'audiooutput');
      setAudioOutputs(outputs);
      if (outputs.length > 0 && !selectedDeviceId) {
        setSelectedDeviceId(outputs[0].deviceId);
      }
    } catch (e) {
      console.error("Error enumerating devices:", e);
    }
  }, [selectedDeviceId]);

  useEffect(() => {
    refreshAudioOutputs();
    if (navigator.mediaDevices?.addEventListener) {
      navigator.mediaDevices.addEventListener('devicechange', refreshAudioOutputs);
      return () => {
        navigator.mediaDevices.removeEventListener('devicechange', refreshAudioOutputs);
      };
    }
  }, [refreshAudioOutputs]);

  const selectAudioDevice = async (deviceId) => {
    setSelectedDeviceId(deviceId);
    setShowDeviceModal(false);
    const audioTarget = isSwapped ? localVideoRef.current : remoteVideoRef.current;
    if (audioTarget && typeof audioTarget.setSinkId === 'function') {
      try {
        await audioTarget.setSinkId(deviceId);
      } catch (e) {
        console.error("Error setting sink id:", e);
      }
    }
  };

  const isHeadphoneActive = () => {
    const current = audioOutputs.find(d => d.deviceId === selectedDeviceId);
    if (!current) return false;
    const label = (current.label || '').toLowerCase();
    return label.includes('headphone') || label.includes('earphone') || label.includes('headset') || 
           label.includes('bluetooth') || label.includes('airpods') || label.includes('buds');
  };

  const toggleMute = () => {
    const nextMuted = !isMuted;
    setIsMuted(nextMuted);
    webRtcEngine.toggleMute(nextMuted);
  };

  const toggleVideo = () => {
    const nextVideo = !isVideoEnabled;
    setIsVideoEnabled(nextVideo);
    webRtcEngine.toggleVideo(nextVideo);
  };

  const toggleHoldCall = async () => {
    const nextHold = !isHeld;
    setIsHeld(nextHold);
    await webRtcEngine.toggleHold(nextHold);
  };

  const handleDtmfPress = (digit) => {
    webRtcEngine.sendDtmf(digit);
  };

  const myPhone = webRtcEngine.currentUser?.phoneNumber || '';
  const isMeCaller = callData.callerNumber === myPhone;
  const peerName = isMeCaller ? (callData.calleeName || callData.calleeNumber || 'User') : (callData.callerName || callData.callerNumber || 'Caller');
  const peerPhone = isMeCaller ? (callData.calleeNumber || '') : (callData.callerNumber || '');
  const rawAvatar = isMeCaller ? callData.calleeProfilePic : callData.callerProfilePic;
  const peerAvatar = formatAvatarUrl(rawAvatar);
  const isAnswered = callData.status === 'ANSWERED';
  const isReconnecting = callData.connectionStatusText === 'Reconnecting...';
  const heldByMe = isHeld && (!callData.heldBy || callData.heldBy === myPhone);

  const qualityColor = callQuality.bars >= 4
    ? '#00E676'
    : (callQuality.bars === 3 ? '#FFB300' : '#EF4444');
  const qualityText = isReconnecting
    ? 'Reconnecting...'
    : (callQuality.badge || (isVideoCall ? 'HD Video' : 'HD Audio'));

  const statusLabel = isReconnecting
    ? 'Reconnecting...'
    : (isAnswered
      ? (durationStr || '00:00')
      : (callData.connectionStatusText || (callData.status === 'RINGING' ? 'Ringing...' : 'Calling...')));

  return (
    <div className="liquid-glass-bg" style={{ position: 'relative', height: '100%', width: '100%', overflow: 'hidden' }}>
      
      {/* Floating Notice / Upgrade Feedback Banner */}
      {upgradeNotice && (
        <div style={{
          position: 'absolute', top: '24px', left: '50%', transform: 'translateX(-50%)',
          backgroundColor: 'rgba(15, 23, 42, 0.9)', color: '#fff', padding: '10px 24px', borderRadius: '24px',
          fontWeight: '800', fontSize: '13px', zIndex: 110, border: '1px solid #FFD600',
          boxShadow: '0 8px 24px rgba(0,0,0,0.6)', display: 'flex', alignItems: 'center', gap: '8px',
          backdropFilter: 'blur(12px)'
        }}>
          <span>{upgradeNotice}</span>
        </div>
      )}

      {callData.videoUpgradeStatus === 'REQUESTED' && webRtcEngine.didIRequestVideoUpgrade && !upgradeNotice && (
        <div style={{
          position: 'absolute', top: '24px', left: '50%', transform: 'translateX(-50%)',
          backgroundColor: 'rgba(15, 23, 42, 0.9)', color: '#fff', padding: '8px 20px', borderRadius: '24px',
          fontWeight: '800', fontSize: '13px', zIndex: 110, border: '1px solid rgba(0, 230, 118, 0.5)',
          boxShadow: '0 8px 24px rgba(0,0,0,0.6)', display: 'flex', alignItems: 'center', gap: '10px',
          backdropFilter: 'blur(12px)'
        }}>
          <span style={{ width: '8px', height: '8px', borderRadius: '50%', backgroundColor: '#00E676', display: 'inline-block' }}></span>
          <span>Requesting Video Call... Waiting for answer</span>
        </div>
      )}

      {/* Remote Video / Audio Element */}
      {isVideoCall ? (
        <video
          ref={remoteVideoRefCb}
          autoPlay
          playsInline
          style={{
            width: '100%', height: '100%', objectFit: 'cover',
            transform: isSwapped && webRtcEngine.isFrontCamera ? 'scaleX(-1)' : 'none'
          }}
        />
      ) : (
        <audio 
          ref={remoteVideoRefCb} 
          autoPlay 
        />
      )}

      {/* Video Call Top Header Overlay (Matching Android ActiveVideoCallScreen) */}
      {isVideoCall && (
        <div style={{
          position: 'absolute', top: 0, left: 0, right: 0,
          background: 'linear-gradient(180deg, rgba(0,0,0,0.85) 0%, rgba(0,0,0,0.4) 65%, transparent 100%)',
          padding: '18px 20px 28px 20px',
          display: 'flex', flexDirection: 'column', alignItems: 'center',
          zIndex: 25, pointerEvents: 'none'
        }}>
          <div style={{
            fontSize: '19px', fontWeight: '900', color: '#fff',
            textShadow: '0 2px 8px rgba(0,0,0,0.75)', marginBottom: '6px'
          }}>
            {peerName}
          </div>
          <div style={{
            display: 'flex', alignItems: 'center', gap: '8px',
            backgroundColor: 'rgba(15, 23, 42, 0.65)', backdropFilter: 'blur(12px)',
            padding: '4px 12px', borderRadius: '999px',
            border: '1px solid rgba(255,255,255,0.18)'
          }}>
            <span style={{
              fontFamily: 'monospace', fontWeight: '800', fontSize: '13px',
              color: isHeld ? '#FFB300' : '#00E676'
            }}>
              {isHeld ? (heldByMe ? 'ON HOLD (YOU)' : `ON HOLD BY ${peerName.toUpperCase()}`) : statusLabel}
            </span>
            {isAnswered && !isHeld && (
              <>
                <span style={{ color: 'rgba(255,255,255,0.3)' }}>•</span>
                <span style={{
                  display: 'inline-flex', alignItems: 'center', gap: '5px',
                  fontSize: '11px', fontWeight: '800', color: qualityColor
                }}>
                  <span style={{ width: '7px', height: '7px', borderRadius: '50%', backgroundColor: qualityColor }} />
                  {qualityText}
                  {callQuality.rttMs > 0 ? ` (${callQuality.rttMs}ms)` : ''}
                </span>
              </>
            )}
          </div>
          {isAnswered && (
            <div style={{
              marginTop: '10px',
              display: 'inline-flex',
              alignItems: 'center',
              padding: '3px',
              borderRadius: '999px',
              backgroundColor: 'rgba(0,0,0,0.52)',
              border: '1px solid rgba(255,255,255,0.22)',
              pointerEvents: 'auto'
            }}>
              <button
                type="button"
                onClick={() => webRtcEngine.setAudioVideoCallMode(false)}
                style={{
                  display: 'inline-flex',
                  alignItems: 'center',
                  gap: '5px',
                  padding: '6px 12px',
                  borderRadius: '999px',
                  border: 'none',
                  cursor: 'pointer',
                  backgroundColor: 'transparent',
                  color: 'rgba(255,255,255,0.85)',
                  fontSize: '11px',
                  fontWeight: '800'
                }}
              >
                <Volume2 size={13} />
                <span>Audio</span>
              </button>
              <button
                type="button"
                style={{
                  display: 'inline-flex',
                  alignItems: 'center',
                  gap: '5px',
                  padding: '6px 12px',
                  borderRadius: '999px',
                  border: 'none',
                  cursor: 'default',
                  backgroundColor: '#00E676',
                  color: '#06131F',
                  fontSize: '11px',
                  fontWeight: '800'
                }}
              >
                <Video size={14} />
                <span>HD Video</span>
              </button>
            </div>
          )}
        </div>
      )}

      {/* Local Video (Floating Picture-in-Picture with Tap-to-Swap) */}
      {isVideoCall && (
        <div
          onClick={() => setIsSwapped(prev => !prev)}
          title="Tap to swap main & PiP video"
          style={{
            position: 'absolute', top: '82px', right: '20px',
            width: '124px', height: '170px', borderRadius: '18px',
            overflow: 'hidden', border: '1.5px solid rgba(255, 255, 255, 0.35)',
            boxShadow: '0 12px 30px rgba(0,0,0,0.65)', zIndex: 30,
            background: '#0B0F19', cursor: 'pointer'
          }}
        >
          <video
            ref={localVideoRefCb}
            autoPlay
            playsInline
            style={{
              width: '100%', height: '100%', objectFit: 'cover',
              transform: !isSwapped && webRtcEngine.isFrontCamera ? 'scaleX(-1)' : 'none'
            }}
          />
          <button
            type="button"
            onClick={(e) => {
              e.stopPropagation();
              webRtcEngine.switchCamera();
            }}
            style={{
              position: 'absolute', bottom: '6px', right: '6px',
              width: '28px', height: '28px', borderRadius: '50%',
              backgroundColor: 'rgba(0, 0, 0, 0.65)', border: '1px solid rgba(255,255,255,0.4)',
              color: '#fff', display: 'flex', alignItems: 'center', justifyContent: 'center',
              cursor: 'pointer', padding: 0
            }}
            title="Flip Camera"
          >
            <SwitchCamera size={14} />
          </button>
        </div>
      )}

      {/* Audio Call Liquid Glass Central Hero */}
      {!isVideoCall && (
        <div style={{
          position: 'absolute', top: 0, left: 0, right: 0, bottom: 0,
          display: 'flex', flexDirection: 'column', alignItems: 'center', justifyContent: 'center',
          padding: '24px', zIndex: 10
        }}>
          {/* Avatar with Pulsing Halo Waves */}
          <div style={{ position: 'relative', width: '144px', height: '144px', marginBottom: '28px' }}>
            {isAnswered && !isHeld && (
              <>
                <div className="pulsing-halo-ring" />
                <div className="pulsing-halo-ring-2" />
              </>
            )}

            <div style={{
              width: '100%', height: '100%', borderRadius: '50%',
              backgroundColor: '#1E293B', border: '3px solid rgba(255, 255, 255, 0.35)',
              boxShadow: '0 16px 40px rgba(0, 0, 0, 0.5), inset 0 2px 4px rgba(255, 255, 255, 0.2)',
              overflow: 'hidden', display: 'flex', alignItems: 'center', justifyContent: 'center',
              position: 'relative', zIndex: 2
            }}>
              {peerAvatar ? (
                <img 
                  src={peerAvatar} 
                  alt={peerName} 
                  style={{ width: '100%', height: '100%', objectFit: 'cover' }}
                  onError={(e) => {
                    if (e.target.parentElement) e.target.style.display = 'none';
                  }}
                />
              ) : (
                <div style={{
                  fontSize: '48px', fontWeight: '900', color: '#00E676',
                  textShadow: '0 2px 8px rgba(0,0,0,0.5)'
                }}>
                  {peerName.charAt(0).toUpperCase()}
                </div>
              )}
            </div>
          </div>

          {/* Peer Name & Phone */}
          <h2 style={{ 
            fontSize: '34px', fontWeight: '900', marginBottom: '4px', 
            color: '#FFFFFF', textAlign: 'center', letterSpacing: '0.5px',
            textShadow: '0 2px 12px rgba(0,0,0,0.6)'
          }}>
            {peerName}
          </h2>

          {peerPhone && (
            <div style={{ fontSize: '15px', fontWeight: '600', color: 'rgba(255, 255, 255, 0.7)', marginBottom: '14px' }}>
              {peerPhone}
            </div>
          )}

          {/* Status & Duration + HD Quality Row (Matching Android ActiveAudioCallScreen) */}
          {isHeld ? (
            <div className="on-hold-pulse" style={{ 
              padding: '8px 22px', backgroundColor: 'rgba(255, 179, 0, 0.22)', 
              color: '#FFB300', border: '1.5px solid #FFB300',
              borderRadius: '9999px', fontWeight: '900', fontSize: '13px', letterSpacing: '1px',
              display: 'flex', alignItems: 'center', gap: '8px', backdropFilter: 'blur(16px)'
            }}>
              <Pause size={15} />
              <span>{heldByMe ? 'CALL ON HOLD (TAP PLAY TO RESUME)' : `ON HOLD BY ${peerName.toUpperCase()}`}</span>
            </div>
          ) : (
            <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'center', gap: '8px' }}>
              <div style={{ display: 'flex', alignItems: 'center', gap: '8px', flexWrap: 'wrap', justifyContent: 'center' }}>
                <div className="liquid-glass-chip" style={{ 
                  padding: '7px 18px', fontWeight: '800', fontSize: '14px', letterSpacing: '1.2px',
                  boxShadow: '0 6px 18px rgba(0,0,0,0.3)', display: 'flex', alignItems: 'center', gap: '8px',
                  fontFamily: isAnswered ? 'monospace' : 'inherit'
                }}>
                  {isAnswered && (
                    <span style={{ width: '8px', height: '8px', borderRadius: '50%', backgroundColor: '#00E676', display: 'inline-block' }} />
                  )}
                  <span>{statusLabel}</span>
                </div>

                {isAnswered && (
                  <>
                    {/* Network Quality & 48kHz HD Audio Badge */}
                    <div style={{
                      padding: '6px 12px',
                      borderRadius: '14px',
                      backgroundColor: `${qualityColor}26`,
                      border: `1px solid ${qualityColor}73`,
                      display: 'flex',
                      alignItems: 'center',
                      gap: '6px'
                    }}>
                      <span style={{ width: '7px', height: '7px', borderRadius: '50%', backgroundColor: qualityColor }} />
                      <span style={{ fontFamily: 'monospace', fontWeight: '800', fontSize: '11px', color: qualityColor }}>
                        {qualityText}{callQuality.rttMs > 0 ? ` • ${callQuality.rttMs}ms` : ''}
                      </span>
                    </div>

                    {/* Voice Focus (48kHz Opus FEC) Badge */}
                    <div style={{
                      padding: '6px 10px',
                      borderRadius: '14px',
                      backgroundColor: 'rgba(0, 230, 118, 0.16)',
                      border: '1px solid rgba(0, 230, 118, 0.35)',
                      fontFamily: 'monospace',
                      fontWeight: '800',
                      fontSize: '10px',
                      color: '#00E676'
                    }}>
                      {isHeadphoneActive() ? 'Voice Focus (HD)' : 'Voice Focus (SPK)'}
                    </div>
                  </>
                )}
              </div>

              {isAnswered && (
                <div style={{
                  marginTop: '4px',
                  display: 'inline-flex',
                  alignItems: 'center',
                  padding: '3px',
                  borderRadius: '999px',
                  backgroundColor: 'rgba(0,0,0,0.52)',
                  border: '1px solid rgba(255,255,255,0.22)'
                }}>
                  <button
                    type="button"
                    style={{
                      display: 'inline-flex',
                      alignItems: 'center',
                      gap: '5px',
                      padding: '6px 12px',
                      borderRadius: '999px',
                      border: 'none',
                      cursor: 'default',
                      backgroundColor: '#00E676',
                      color: '#06131F',
                      fontSize: '11px',
                      fontWeight: '800'
                    }}
                  >
                    <Volume2 size={13} />
                    <span>Audio</span>
                  </button>
                  <button
                    type="button"
                    onClick={() => {
                      if (!webRtcEngine.didIRequestVideoUpgrade) {
                        setUpgradeNotice("Requesting video call...");
                        webRtcEngine.setAudioVideoCallMode(true);
                      }
                    }}
                    style={{
                      display: 'inline-flex',
                      alignItems: 'center',
                      gap: '5px',
                      padding: '6px 12px',
                      borderRadius: '999px',
                      border: 'none',
                      cursor: 'pointer',
                      backgroundColor: webRtcEngine.didIRequestVideoUpgrade ? 'rgba(255, 179, 0, 0.3)' : 'transparent',
                      color: webRtcEngine.didIRequestVideoUpgrade ? '#FFB300' : 'rgba(255,255,255,0.85)',
                      fontSize: '11px',
                      fontWeight: '800'
                    }}
                  >
                    <Video size={14} />
                    <span>{webRtcEngine.didIRequestVideoUpgrade ? 'Calling Video...' : 'HD Video'}</span>
                  </button>
                </div>
              )}

              {/* Active Caller Tune Banner while ringing */}
              {!isAnswered && isMeCaller && callData.callerTuneTitle && (
                <div style={{
                  marginTop: '6px',
                  padding: '6px 14px',
                  borderRadius: '999px',
                  backgroundColor: 'rgba(103, 80, 164, 0.35)',
                  border: '1px solid rgba(208, 188, 255, 0.45)',
                  color: '#EADDFF',
                  fontSize: '12px',
                  fontWeight: '700',
                  display: 'flex',
                  alignItems: 'center',
                  gap: '6px',
                  backdropFilter: 'blur(12px)'
                }}>
                  <Music size={13} color="#D0BCFF" />
                  <span>Playing Caller Tune: {callData.callerTuneTitle}</span>
                </div>
              )}

              {/* Weak Network Warning Banner */}
              {isAnswered && callQuality.bars < 2 && (
                <div style={{
                  marginTop: '4px',
                  padding: '5px 12px',
                  borderRadius: '12px',
                  backgroundColor: 'rgba(239, 68, 68, 0.22)',
                  border: '1px solid rgba(239, 68, 68, 0.45)',
                  color: '#FCA5A5',
                  fontSize: '11px',
                  fontWeight: '700'
                }}>
                  Weak network — dynamically boosting packet recovery
                </div>
              )}
            </div>
          )}
        </div>
      )}

      {/* In-Call DTMF Dialpad Overlay Modal */}
      {showDtmfKeypad && (
        <div style={{
          position: 'absolute', top: 0, left: 0, right: 0, bottom: 0,
          backgroundColor: 'rgba(5, 8, 17, 0.85)', backdropFilter: 'blur(20px)',
          display: 'flex', flexDirection: 'column', alignItems: 'center', justifyContent: 'center',
          zIndex: 80, padding: '20px'
        }}>
          <div className="liquid-glass-card" style={{ width: '100%', maxWidth: '320px', padding: '24px 20px', display: 'flex', flexDirection: 'column', alignItems: 'center' }}>
            <div style={{ width: '100%', display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: '18px' }}>
              <div style={{ display: 'flex', alignItems: 'center', gap: '8px' }}>
                <Grid size={20} color="#00E676" />
                <span style={{ fontWeight: '800', fontSize: '16px', color: '#fff' }}>Touch Tone Keypad</span>
              </div>
              <button 
                type="button"
                onClick={() => setShowDtmfKeypad(false)}
                style={{ background: 'none', border: 'none', color: '#fff', cursor: 'pointer', padding: '4px' }}
              >
                <X size={20} />
              </button>
            </div>

            <div style={{ display: 'grid', gridTemplateColumns: 'repeat(3, 1fr)', gap: '14px', width: '100%', maxWidth: '240px' }}>
              {DTMF_KEYS.map(digit => (
                <div key={digit} style={{ display: 'flex', justifyContent: 'center' }}>
                  <button
                    type="button"
                    className="glass-keypad-btn"
                    onClick={() => handleDtmfPress(digit)}
                    style={{ width: '64px', height: '64px' }}
                  >
                    <span style={{ fontSize: '24px', fontWeight: '800' }}>{digit}</span>
                  </button>
                </div>
              ))}
            </div>
          </div>
        </div>
      )}

      {/* Floating Liquid Glass Controls Dock */}
      <div style={{
        position: 'absolute', bottom: '34px', left: '50%', transform: 'translateX(-50%)',
        display: 'flex', alignItems: 'center', gap: '14px', zIndex: 50,
        padding: '12px 18px', borderRadius: '36px',
        background: 'rgba(15, 23, 42, 0.55)', backdropFilter: 'blur(24px)',
        WebkitBackdropFilter: 'blur(24px)', border: '1px solid rgba(255, 255, 255, 0.16)',
        boxShadow: '0 16px 40px rgba(0, 0, 0, 0.5)'
      }}>
        {/* Mute Button */}
        <button 
          type="button"
          className={`glass-control-btn ${isMuted ? 'active' : ''}`}
          onClick={toggleMute}
          title={isMuted ? "Unmute Microphone" : "Mute Microphone"}
        >
          {isMuted ? <MicOff size={24} color="#00E676" /> : <Mic size={24} color="#fff" />}
        </button>

        {/* DTMF Keypad Overlay Button */}
        <button 
          type="button"
          className={`glass-control-btn ${showDtmfKeypad ? 'active' : ''}`}
          onClick={() => setShowDtmfKeypad(!showDtmfKeypad)}
          title="Keypad (DTMF Dial tones for IVR)"
        >
          <Grid size={24} color={showDtmfKeypad ? "#00E676" : "#fff"} />
        </button>

        {/* Audio Output (Speaker / Headphones) */}
        {audioOutputs.length > 0 && (
          <button 
            type="button"
            className={`glass-control-btn ${isHeadphoneActive() ? 'active' : ''}`}
            onClick={() => {
              if (audioOutputs.length > 1) setShowDeviceModal(true);
              else refreshAudioOutputs();
            }}
            title="Audio Output Device (Speaker / Headset)"
          >
            {isHeadphoneActive() ? <Headphones size={24} color="#00E676" /> : <Volume2 size={24} color="#fff" />}
          </button>
        )}

        {/* Hold / Resume Call Button */}
        <button 
          type="button"
          className={`glass-control-btn ${isHeld ? 'warn' : ''}`}
          onClick={toggleHoldCall}
          title={isHeld ? "Resume Call" : "Hold Call"}
        >
          {isHeld ? <Play size={24} color="#FFB300" /> : <Pause size={24} color="#fff" />}
        </button>

        {/* Video Toggle / Upgrade Button */}
        {isVideoCall ? (
          <button 
            type="button"
            className={`glass-control-btn ${!isVideoEnabled ? 'warn' : ''}`}
            onClick={toggleVideo}
            title={isVideoEnabled ? "Turn Off Video" : "Turn On Video"}
          >
            {!isVideoEnabled ? <VideoOff size={24} color="#FFB300" /> : <Video size={24} color="#fff" />}
          </button>
        ) : (
          <button 
            type="button"
            className="glass-control-btn"
            onClick={async () => {
              setUpgradeNotice("Requesting video call...");
              await webRtcEngine.requestVideoUpgrade();
            }}
            title="Switch to Video Call"
          >
            <Video size={24} color="#fff" />
          </button>
        )}

        {/* End Call Button */}
        <button 
          type="button"
          className="glass-control-btn danger"
          onClick={onEndCall}
          title="End Call"
        >
          <PhoneOff size={26} color="#fff" />
        </button>
      </div>

      {/* Audio Output Device Modal */}
      {showDeviceModal && (
        <div style={{
          position: 'absolute', top: 0, left: 0, right: 0, bottom: 0,
          backgroundColor: 'rgba(5, 8, 17, 0.85)', backdropFilter: 'blur(16px)',
          display: 'flex', alignItems: 'center', justifyContent: 'center',
          zIndex: 100, padding: '20px'
        }}>
          <div className="liquid-glass-card" style={{ width: '100%', maxWidth: '380px', padding: '24px' }}>
            <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: '20px' }}>
              <div style={{ display: 'flex', alignItems: 'center', gap: '8px' }}>
                <Headphones size={22} color="#00E676" />
                <h3 style={{ fontSize: '18px', fontWeight: '800', margin: 0, color: '#fff' }}>Audio Output Device</h3>
              </div>
              <button 
                type="button"
                onClick={() => setShowDeviceModal(false)}
                style={{ background: 'none', border: 'none', cursor: 'pointer', color: '#fff', padding: '4px' }}
              >
                <X size={20} />
              </button>
            </div>

            <div style={{ display: 'flex', flexDirection: 'column', gap: '10px' }}>
              {audioOutputs.map((device, index) => {
                const isSelected = (selectedDeviceId === device.deviceId) || (!selectedDeviceId && index === 0);
                const label = device.label || `Speaker / Device ${index + 1}`;
                const isHeadphone = label.toLowerCase().includes('headphone') || 
                                    label.toLowerCase().includes('earphone') || 
                                    label.toLowerCase().includes('headset') || 
                                    label.toLowerCase().includes('bluetooth') ||
                                    label.toLowerCase().includes('airpods') ||
                                    label.toLowerCase().includes('buds');

                return (
                  <div
                    key={device.deviceId || index}
                    onClick={() => selectAudioDevice(device.deviceId)}
                    style={{
                      padding: '12px 16px',
                      borderRadius: '14px',
                      display: 'flex',
                      alignItems: 'center',
                      justifyContent: 'space-between',
                      cursor: 'pointer',
                      backgroundColor: isSelected ? 'rgba(0, 230, 118, 0.2)' : 'rgba(255, 255, 255, 0.08)',
                      border: isSelected ? '1px solid #00E676' : '1px solid rgba(255, 255, 255, 0.12)',
                      transition: 'all 0.18s ease'
                    }}
                  >
                    <div style={{ display: 'flex', alignItems: 'center', gap: '12px' }}>
                      {isHeadphone ? <Headphones size={18} color={isSelected ? "#00E676" : "#fff"} /> : <Volume2 size={18} color={isSelected ? "#00E676" : "#fff"} />}
                      <span style={{ fontWeight: '700', fontSize: '13px', color: '#fff' }}>{label}</span>
                    </div>
                    {isSelected && <Check size={18} color="#00E676" />}
                  </div>
                );
              })}
            </div>
          </div>
        </div>
      )}

      {/* Video Upgrade Request Modal */}
      {videoUpgradeRequested && (
        <div style={{
          position: 'absolute', top: 0, left: 0, right: 0, bottom: 0,
          backgroundColor: 'rgba(5, 8, 17, 0.85)', backdropFilter: 'blur(16px)',
          display: 'flex', alignItems: 'center', justifyContent: 'center',
          zIndex: 100, padding: '20px'
        }}>
          <div className="liquid-glass-card" style={{ width: '100%', maxWidth: '340px', padding: '24px', textAlign: 'center' }}>
            <h3 style={{ fontSize: '22px', fontWeight: '900', marginBottom: '12px', color: '#fff' }}>Switch to Video Call</h3>
            <p style={{ fontWeight: '600', marginBottom: '24px', color: 'rgba(255, 255, 255, 0.8)', fontSize: '14px' }}>
              {peerName} wants to turn on camera and switch this to a video call.
            </p>
            <div style={{ display: 'flex', gap: '14px' }}>
              <button 
                type="button"
                className="neo-btn" 
                style={{ flex: 1, backgroundColor: 'rgba(255, 255, 255, 0.15)', color: '#fff', border: '1px solid rgba(255,255,255,0.2)' }}
                onClick={() => {
                  setVideoUpgradeRequested(false);
                  webRtcEngine.declineVideoUpgrade();
                }}
              >
                Decline
              </button>
              <button 
                type="button"
                className="neo-btn" 
                style={{ flex: 1, backgroundColor: '#00E676', color: '#000', fontWeight: '900', border: 'none' }}
                onClick={() => {
                  setVideoUpgradeRequested(false);
                  webRtcEngine.acceptVideoUpgrade();
                }}
              >
                Accept
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
