package io.dropbridge.app;

import android.content.Context;
import org.json.JSONObject;
import org.webrtc.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.RejectedExecutionException;

/**
 * Native WebRTC data-channel transport, wire-compatible with web/app.js.
 * Only encrypted application packets are passed through this class; the
 * room client owns invite authentication, ECDH, AES-GCM and file ordering.
 */
public final class RtcLink implements AutoCloseable {
    public interface Listener {
        void onSignal(JSONObject signal);
        void onReady(boolean ready);
        void onText(String encrypted);
        void onBinary(byte[] wire);
    }
    private static final int MAX_FRAME = 96 * 1024;
    private static final long MAX_BUFFER = 4L * 1024L * 1024L;
    private static PeerConnectionFactory factory;
    private static boolean initializationFailed;
    public static synchronized boolean available(Context ctx) {
        if (factory != null) return true;
        if (initializationFailed) return false;
        try {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions
                    .builder(ctx.getApplicationContext()).setEnableInternalTracer(false)
                    .createInitializationOptions());
            factory = PeerConnectionFactory.builder().createPeerConnectionFactory();
            return factory != null;
        } catch (RuntimeException | LinkageError e) {
            initializationFailed = true;
            return false;
        }
    }

    private final String localId, remoteId;
    private final boolean initiator, online;
    private final Listener listener;
    private final ScheduledExecutorService serial = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "DropBridge-RTC"); t.setDaemon(true); return t;
    });
    private final Object channelLock = new Object();
    // Separate from channelLock: native callbacks must never wait for a send
    // that may itself be waiting on the WebRTC thread.
    private final Object bufferSignal = new Object();
    private long bufferGeneration;
    private void signalBufferChange() {
        synchronized(bufferSignal) { bufferGeneration++; bufferSignal.notifyAll(); }
    }
    public long bufferVersion() { synchronized(bufferSignal) { return bufferGeneration; } }
    public void awaitBufferChange(long version) throws InterruptedException {
        synchronized(bufferSignal) {
            // Bounded fallback also handles devices that omit buffer callbacks.
            if(version==bufferGeneration && ready()) bufferSignal.wait(20);
        }
    }
    private final Map<Integer,List<IceCandidate>> earlyIce = new HashMap<>();
    private volatile boolean stopped, opened;
    private volatile String routeLabel="Direct (route unverified)";
    private PeerConnection pc;
    private DataChannel dc;
    private int epoch, retries;
    private String mode = "local";
    private boolean remoteSet, retryPending;

    public RtcLink(Context ctx, String localId, String remoteId, boolean initiator,
                   boolean online, Listener listener) {
        if (!available(ctx)) throw new IllegalStateException("Native WebRTC unavailable");
        this.localId = localId;
        this.remoteId = remoteId;
        this.initiator = initiator && localId.compareTo(remoteId) < 0;
        this.online = online;
        this.listener = listener;
    }
    public void start() { post(() -> { if (initiator && pc == null) offer("local"); }); }

    private void post(Runnable r) {
        if (stopped) return;
        try { serial.execute(() -> { if (!stopped) { try { r.run(); } catch (Exception e) { updateReady(false); } } }); }
        catch (RejectedExecutionException ignored) {}
    }
    private void later(Runnable r, long delay) {
        if (stopped) return;
        try { serial.schedule(() -> { if (!stopped) { try { r.run(); } catch (Exception e) { updateReady(false); } } }, delay, TimeUnit.MILLISECONDS); }
        catch (RejectedExecutionException ignored) {}
    }
    private void updateReady(boolean value) {
        if (opened != value) {
            opened = value;
            listener.onReady(value);
        }
    }
    private void emit(JSONObject payload) { if (!stopped) listener.onSignal(payload); }
    private JSONObject object(Object... kv) {
        JSONObject o = new JSONObject();
        try { for (int i=0;i<kv.length;i+=2) o.put((String)kv[i],kv[i+1]); }
        catch (Exception e) { throw new IllegalArgumentException(e); }
        return o;
    }
    private JSONObject body(Object... kv) {
        JSONObject o=object("epoch",epoch,"mode",mode);
        try { for (int i=0;i<kv.length;i+=2) o.put((String)kv[i],kv[i+1]); }
        catch (Exception e) { throw new IllegalArgumentException(e); }
        return o;
    }
    private boolean active(PeerConnection current, int generation) {
        return !stopped && pc == current && epoch == generation;
    }

    private PeerConnection newConnection(String requestedMode, int generation) {
        List<IceCandidate> retained=earlyIce.remove(generation);
        closeConnection();
        earlyIce.clear();
        if (retained!=null) earlyIce.put(generation,retained);
        epoch=generation; mode=requestedMode; remoteSet=false;
        List<PeerConnection.IceServer> servers = "online".equals(mode) && online
                ? Collections.singletonList(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
                : Collections.emptyList();
        PeerConnection.RTCConfiguration config = new PeerConnection.RTCConfiguration(servers);
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        config.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE;
        pc=factory.createPeerConnection(config, new PeerConnection.Observer() {
            @Override public void onSignalingChange(PeerConnection.SignalingState s) {}
            @Override public void onIceConnectionChange(PeerConnection.IceConnectionState s) {
                if (s==PeerConnection.IceConnectionState.FAILED || s==PeerConnection.IceConnectionState.DISCONNECTED)
                    post(() -> { if (epoch==generation && !ready()) retry(); });
            }
            @Override public void onIceConnectionReceivingChange(boolean receiving) {}
            @Override public void onIceGatheringChange(PeerConnection.IceGatheringState s) {}
            @Override public void onIceCandidate(IceCandidate c) {
                post(() -> { if (epoch==generation && pc!=null)
                    emit(body("candidate",object("candidate",c.sdp,"sdpMid",c.sdpMid,"sdpMLineIndex",c.sdpMLineIndex))); });
            }
            @Override public void onIceCandidatesRemoved(IceCandidate[] candidates) {}
            @Override public void onAddStream(MediaStream stream) {}
            @Override public void onRemoveStream(MediaStream stream) {}
            @Override public void onDataChannel(DataChannel channel) {
                post(() -> { if (epoch==generation && !initiator && pc!=null) attach(channel,generation);
                               else { channel.close(); channel.dispose(); } });
            }
            @Override public void onRenegotiationNeeded() {}
            @Override public void onAddTrack(RtpReceiver receiver, MediaStream[] streams) {}
        });
        if (pc==null) throw new IllegalStateException("WebRTC peer unavailable");
        return pc;
    }

    private void attach(DataChannel channel, int generation) {
        if (channel==null || !channel.label().equals("dropbridge")) {
            if (channel!=null) { channel.close(); channel.dispose(); } return;
        }
        synchronized(channelLock) {
            if (dc!=null) { dc.unregisterObserver(); dc.close(); dc.dispose(); }
            dc=channel;
        }
        channel.registerObserver(new DataChannel.Observer() {
            @Override public void onBufferedAmountChange(long previousAmount) { signalBufferChange(); }
            @Override public void onStateChange() { signalBufferChange(); post(() -> channelState(channel,generation)); }
            @Override public void onMessage(DataChannel.Buffer buffer) {
                ByteBuffer source=buffer.data.asReadOnlyBuffer();
                if (source.remaining()==0 || source.remaining()>MAX_FRAME) return;
                byte[] bytes=new byte[source.remaining()];source.get(bytes);
                boolean binary=buffer.binary;
                post(() -> {
                    if (epoch!=generation || dc!=channel || !ready()) return;
                    if (binary) listener.onBinary(bytes);
                    else listener.onText(new String(bytes,StandardCharsets.UTF_8));
                });
            }
        });
        channelState(channel,generation);
    }
    private void channelState(DataChannel channel,int generation) {
        if (dc!=channel || epoch!=generation) return;
        DataChannel.State state=channel.state();
        boolean ready=state==DataChannel.State.OPEN;
        updateReady(ready);
        if (ready) { retries=0; retryPending=false; inspectRoute(generation); }
        else if (state==DataChannel.State.CLOSED) retry();
    }
    private void retry() {
        if (retryPending || ready() || retries>=3 || pc==null) return;
        retryPending=true;
        final int expected=epoch;
        later(() -> {
            retryPending=false;
            if (expected!=epoch || ready()) return;
            retries++;
            if (initiator) offer(online?"online":"local");
            else emit(object("reconnect",true,"epoch",epoch));
        },1600);
    }

    private abstract static class Sdp implements SdpObserver {
        @Override public void onCreateSuccess(SessionDescription desc) {}
        @Override public void onSetSuccess() {}
        @Override public void onCreateFailure(String error) {}
        @Override public void onSetFailure(String error) {}
    }
    private void setLocal(PeerConnection current, int generation, SessionDescription desc) {
        current.setLocalDescription(new Sdp() {
            @Override public void onSetSuccess() { post(() -> {
                if (active(current,generation)) emit(body("description", object("type",desc.type.canonicalForm(),"sdp",desc.description)));
            }); }
            @Override public void onSetFailure(String error) { post(() -> { if(active(current,generation))retry(); }); }
        },desc);
    }
    private void offer(String requestedMode) {
        if (!initiator || ready()) return;
        int generation=epoch+1;
        PeerConnection current=newConnection(requestedMode,generation);
        DataChannel.Init init=new DataChannel.Init();init.ordered=true;
        attach(current.createDataChannel("dropbridge",init),generation);
        current.createOffer(new Sdp() {
            @Override public void onCreateSuccess(SessionDescription desc) { post(() -> { if(active(current,generation))setLocal(current,generation,desc); }); }
            @Override public void onCreateFailure(String error) { post(() -> { if(active(current,generation))retry(); }); }
        },new MediaConstraints());
        if ("local".equals(requestedMode) && online)
            later(() -> { if(active(current,generation)&&!ready())offer("online"); },7000);
        // An unanswered offer may not trigger an ICE-failed callback.
        later(() -> { if(active(current,generation)&&!ready())retry(); },14000);
    }
    private void setRemote(PeerConnection current,int generation,SessionDescription desc,boolean answer) {
        current.setRemoteDescription(new Sdp() {
            @Override public void onSetSuccess() { post(() -> {
                if(!active(current,generation))return;
                remoteSet=true;
                List<IceCandidate> ice=earlyIce.remove(generation);
                if(ice!=null)for(IceCandidate c:ice)current.addIceCandidate(c);
                if(answer)current.createAnswer(new Sdp(){
                    @Override public void onCreateSuccess(SessionDescription local){post(()->{if(active(current,generation))setLocal(current,generation,local);});}
                    @Override public void onCreateFailure(String error){post(()->{if(active(current,generation))retry();});}
                },new MediaConstraints());
            }); }
            @Override public void onSetFailure(String error) {post(()->{if(active(current,generation))retry();});}
        },desc);
    }
    public void signal(JSONObject signal) {
        if(signal==null)return;
        post(() -> {
            if (signal.optBoolean("reconnect",false)) { if (initiator&&!ready())retry(); return; }
            int generation=signal.optInt("epoch",-1);
            String requested=signal.optString("mode");
            if (generation<1||generation<epoch||generation>epoch+2||
                    (!"local".equals(requested)&&!"online".equals(requested)) ||
                    ("online".equals(requested)&&!online)) return;
            JSONObject description=signal.optJSONObject("description"), candidate=signal.optJSONObject("candidate");
            if(description!=null){
                String type=description.optString("type"),sdp=description.optString("sdp");
                if(sdp.isEmpty()||sdp.length()>18000)return;
                if("offer".equals(type)&&!initiator){
                    if(generation==epoch&&pc!=null)return;
                    PeerConnection current=newConnection(requested,generation);
                    setRemote(current,generation,new SessionDescription(SessionDescription.Type.OFFER,sdp),true);
                }else if("answer".equals(type)&&initiator&&generation==epoch&&pc!=null&&!remoteSet)
                    setRemote(pc,generation,new SessionDescription(SessionDescription.Type.ANSWER,sdp),false);
            } else if(candidate!=null) {
                String value=candidate.optString("candidate"),mid=candidate.optString("sdpMid");
                int index=candidate.optInt("sdpMLineIndex",-1);
                if(value.isEmpty()||value.length()>2000||mid.length()>64||index<0||index>16)return;
                IceCandidate c=new IceCandidate(mid,index,value);
                if(generation==epoch&&pc!=null&&remoteSet)pc.addIceCandidate(c);
                else {List<IceCandidate> queued=earlyIce.computeIfAbsent(generation,k->new ArrayList<>());if(queued.size()<64)queued.add(c);}
            }
        });
    }

    private static boolean localAddress(Object address) {
        if(!(address instanceof String))return false;
        String a=((String)address).toLowerCase(java.util.Locale.ROOT);
        if(a.endsWith(".local")||a.endsWith(".local."))return true;
        if(a.startsWith("fc")||a.startsWith("fd")||a.startsWith("fe80:")||a.equals("::1"))return a.contains(":");
        if(a.startsWith("::ffff:"))a=a.substring(7);
        String[] parts=a.split("\\.");
        if(parts.length!=4)return false;
        try{int[] ip=new int[4];for(int i=0;i<4;i++){ip[i]=Integer.parseInt(parts[i]);if(ip[i]<0||ip[i]>255)return false;}
            return ip[0]==10||ip[0]==127||ip[0]==172&&ip[1]>=16&&ip[1]<=31||ip[0]==192&&ip[1]==168||ip[0]==169&&ip[1]==254;
        }catch(NumberFormatException ignored){return false;}
    }
    private static String classify(RTCStatsReport report) {
        Map<String,RTCStats> stats=report.getStatsMap();String selected=null;
        for(RTCStats rs:stats.values())if("transport".equals(rs.getType())){
            Object pair=rs.getMembers().get("selectedCandidatePairId");
            if(pair instanceof String){
                if(selected!=null&&!selected.equals(pair))return "Direct (route unverified)";
                selected=(String)pair;
            }
        }
        if(selected==null)return "Direct (route unverified)";
        RTCStats pair=stats.get(selected);
        if(pair==null||!"candidate-pair".equals(pair.getType())||!"succeeded".equals(pair.getMembers().get("state")))return "Direct (route unverified)";
        RTCStats l=stats.get(pair.getMembers().get("localCandidateId")),r=stats.get(pair.getMembers().get("remoteCandidateId"));
        if(l==null||r==null)return "Direct (route unverified)";
        Object lt=l.getMembers().get("candidateType"),rt=r.getMembers().get("candidateType");
        if("relay".equals(lt)||"relay".equals(rt))return "TURN relay";
        Object la=l.getMembers().get("address"),ra=r.getMembers().get("address");
        if(la==null)la=l.getMembers().get("ip");if(ra==null)ra=r.getMembers().get("ip");
        if(("host".equals(lt)||"prflx".equals(lt))&&("host".equals(rt)||"prflx".equals(rt))&&localAddress(la)&&localAddress(ra))return "Local direct";
        if(java.util.Arrays.asList("host","prflx","srflx").contains(lt)&&java.util.Arrays.asList("host","prflx","srflx").contains(rt)&&la!=null&&ra!=null)return "Online direct";
        return "Direct (route unverified)";
    }
    private void inspectRoute(int generation){
        PeerConnection current=pc;
        if(current==null||!ready())return;
        current.getStats(report->post(()->{
            if(!active(current,generation)||!ready())return;
            String label=classify(report);
            if(!routeLabel.equals(label)){routeLabel=label;listener.onReady(true);}
        }));
    }
    public String routeLabel(){return routeLabel;}
    public boolean ready() { return opened && !stopped; }
    private boolean send(byte[] wire,boolean binary) {
        if(wire==null||wire.length==0||wire.length>MAX_FRAME||!ready())return false;
        synchronized(channelLock) {
            try {
                return dc!=null&&dc.state()==DataChannel.State.OPEN&&dc.bufferedAmount()<=MAX_BUFFER
                        &&dc.send(new DataChannel.Buffer(ByteBuffer.wrap(wire),binary));
            }catch(RuntimeException e){return false;}
        }
    }
    public boolean sendText(String encrypted) { return encrypted!=null&&send(encrypted.getBytes(StandardCharsets.UTF_8),false); }
    public boolean sendBinary(byte[] wire) { return send(wire,true); }
    private void closeConnection() {
        routeLabel="Direct (route unverified)";updateReady(false);signalBufferChange();
        synchronized(channelLock) {
            DataChannel previous=dc;dc=null;
            if(previous!=null){try{previous.unregisterObserver();previous.close();previous.dispose();}catch(RuntimeException ignored){}}
        }
        PeerConnection previous=pc;pc=null;
        if(previous!=null){try{previous.close();previous.dispose();}catch(RuntimeException ignored){}}
        remoteSet=false;
    }
    @Override public void close() {
        if(stopped)return;stopped=true;
        try { serial.execute(() -> { closeConnection(); earlyIce.clear(); }); }
        catch(RejectedExecutionException ignored){}
        serial.shutdown();
    }
}
