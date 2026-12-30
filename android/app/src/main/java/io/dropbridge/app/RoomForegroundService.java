package io.dropbridge.app;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/** User-visible service for a currently connected-device room. Never restarted
 * automatically from disk or at boot; Leave and Stop close the live session. */
public final class RoomForegroundService extends Service {
    private static final int ROOM_ID=402, TRANSFER_ID=403;
    private static final String ROOM_CHANNEL="dropbridge-room-active", FILE_CHANNEL="dropbridge-file-transfers";
    private static final String STOP="io.dropbridge.app.STOP_ROOM", CANCEL="io.dropbridge.app.CANCEL_TRANSFER";
    static final String INBOX="io.dropbridge.app.OPEN_TRANSFERS";
    private RoomSession session;
    private NotificationManager notifications;
    private PowerManager.WakeLock transferWakeLock;
    private long lastRoomUpdate;
    private String lastSummary="";
    private final Map<String,Long> lastUpdates=new LinkedHashMap<>();
    private final Map<String,String> lastStatuses=new LinkedHashMap<>();
    private boolean started;

    @Override public void onCreate() {
        super.onCreate();
        notifications=getSystemService(NotificationManager.class);
        if(notifications!=null){
            notifications.createNotificationChannel(new NotificationChannel(ROOM_CHANNEL,"Active DropBridge room",NotificationManager.IMPORTANCE_LOW));
            notifications.createNotificationChannel(new NotificationChannel(FILE_CHANNEL,"DropBridge file transfers",NotificationManager.IMPORTANCE_LOW));
        }
        PowerManager power=getSystemService(PowerManager.class);
        if(power!=null){
            transferWakeLock=power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"DropBridge:ActiveFileTransfer");
            transferWakeLock.setReferenceCounted(false);
        }
    }
    @Override public int onStartCommand(Intent intent,int flags,int startId){
        if(!started){
            session=RoomSession.get(this);
            try{
                ServiceCompat.startForeground(this,ROOM_ID,roomNotification("Connecting…",0,0),ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
                started=true;
                session.attachService(this);
            }catch(RuntimeException e){
                session.foregroundUnavailable();stopSelf();return START_NOT_STICKY;
            }
        }
        if(intent!=null&&STOP.equals(intent.getAction()))session.endRoom();
        else if(intent!=null&&CANCEL.equals(intent.getAction())&&intent.getData()!=null){
            String key=intent.getData().getLastPathSegment();
            if(key!=null)session.cancelTransfer(key);
        }
        return START_NOT_STICKY;
    }
    @Override public IBinder onBind(Intent intent){return null;}
    @Override public void onTaskRemoved(Intent rootIntent){
        if(session!=null)session.endRoom();
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }
    @Override public void onDestroy(){
        releaseWakeLock();
        ServiceCompat.stopForeground(this,ServiceCompat.STOP_FOREGROUND_REMOVE);
        // Remove stale in-progress notifications on service termination; keep
        // explicit terminal file receipts so they can be opened afterwards.
        if(notifications!=null)for(String key:lastUpdates.keySet())notifications.cancel(key,TRANSFER_ID);
        if(session!=null)session.detachService(this);
        super.onDestroy();
    }
    private PendingIntent openRoom(boolean inbox) {
        Intent open=new Intent(this,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP|Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if(inbox)open.setAction(INBOX);
        return PendingIntent.getActivity(this,inbox?405:404,open,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
    }
    private PendingIntent stopAction(){
        Intent stop=new Intent(this,RoomForegroundService.class).setAction(STOP);
        return PendingIntent.getService(this,406,stop,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
    }
    private PendingIntent cancelAction(String key) {
        Intent cancel=new Intent(this,RoomForegroundService.class).setAction(CANCEL)
            .setData(new Uri.Builder().scheme("dropbridge-private").authority("cancel").appendPath(key).build());
        return PendingIntent.getService(this,407,cancel,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
    }
    private PendingIntent openFile(RoomClient.Transfer transfer) {
        if(transfer.uri==null||!"content".equals(transfer.uri.getScheme())||
            !getPackageName().concat(".files").equals(transfer.uri.getAuthority()))return openRoom(true);
        Intent open=new Intent(this,OpenReceivedActivity.class).setData(transfer.uri);
        return PendingIntent.getActivity(this,408,open,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
    }
    private Notification roomNotification(String text,int active,int progress) {
        NotificationCompat.Builder n=new NotificationCompat.Builder(this,ROOM_CHANNEL)
            .setSmallIcon(R.drawable.ic_transfer_notification)
            .setContentTitle("DropBridge active room")
            .setContentText(text).setContentIntent(openRoom(false)).setOngoing(true).setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel,"Leave room",stopAction());
        if(active>0)n.setProgress(100,progress,false);
        return n.build();
    }
    private boolean canNotify(){
        return notifications!=null&&(Build.VERSION.SDK_INT<33||checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)==PackageManager.PERMISSION_GRANTED);
    }
    static int percent(long bytes,long size) {
        return size<=0?0:(int)Math.min(100,Math.max(0,100.0*Math.max(0,bytes)/size));
    }
    private void releaseWakeLock(){if(transferWakeLock!=null&&transferWakeLock.isHeld())transferWakeLock.release();}
    void refreshRoom(String state,Collection<RoomClient.Transfer> history) {
        if(!started)return;
        int active=0,pending=0;
        long received=0,total=0;
        for(RoomClient.Transfer tr:history)if(tr.file&&!tr.complete){
            if(tr.canAccept||tr.status.startsWith("Waiting for acceptance")||tr.status.startsWith("Checking"))pending++;
            else{active++;received+=Math.min(tr.size,Math.max(0,tr.bytes));total+=Math.max(0,tr.size);}
        }
        // Keep CPU awake only while file data is actually moving; timeout is
        // a safety bound. Never hold a lock just for an idle connected room.
        if(active>0&&transferWakeLock!=null&&!transferWakeLock.isHeld())try{transferWakeLock.acquire(10L*60L*1000L);}catch(RuntimeException ignored){}
        if(active==0)releaseWakeLock();
        String summary=active>0?active+" active file transfer"+(active==1?"":"s")+" · "+percent(received,total)+"%":
            pending>0?pending+" file request"+(pending==1?"":"s")+" · tap to review":state+" · tap to return to your room";
        long now=SystemClock.elapsedRealtime();
        if(!summary.equals(lastSummary)&&(active==0||now-lastRoomUpdate>=500)||now-lastRoomUpdate>=5000){
            lastSummary=summary;lastRoomUpdate=now;
            if(notifications!=null)try{notifications.notify(ROOM_ID,roomNotification(summary,active,percent(received,total)));}catch(SecurityException ignored){}
        }
    }
    void transferChanged(RoomClient.Transfer tr) {
        if(!started||!tr.file||tr.key==null||!canNotify())return;
        long now=SystemClock.elapsedRealtime();
        Long previous=lastUpdates.get(tr.key);
        String previousStatus=lastStatuses.get(tr.key);
        // Progress events can arrive every 150 ms. Coalesce updates to avoid
        // battery drain and the platform's notification rate limit.
        if(!tr.complete&&previous!=null&&now-previous<1000&&tr.status.equals(previousStatus))return;
        boolean success=tr.complete&&(tr.incoming?tr.uri!=null:tr.status.startsWith("Delivered"));
        String title=tr.complete?(success?(tr.incoming?"File received":"File sent"):"Transfer ended"):
                tr.canAccept?"Incoming file request":tr.incoming?"Receiving file":"Sending file";
        String detail=tr.name+" · "+tr.status;
        if(tr.complete&&success&&tr.incoming)detail=tr.name+" · Received successfully. Tap to open.";
        NotificationCompat.Builder n=new NotificationCompat.Builder(this,FILE_CHANNEL)
            .setSmallIcon(R.drawable.ic_transfer_notification).setContentTitle(title)
            .setContentText(detail).setStyle(new NotificationCompat.BigTextStyle().bigText(detail))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(success&&tr.incoming?openFile(tr):openRoom(true))
            .setOngoing(!tr.complete).setAutoCancel(tr.complete);
        if(!tr.complete){
            int progress=percent(tr.bytes,tr.size);
            if(!tr.canAccept)n.setProgress(100,progress,tr.bytes==0);
            n.addAction(android.R.drawable.ic_menu_close_clear_cancel,"Cancel",cancelAction(tr.key));
            lastUpdates.put(tr.key,now);lastStatuses.put(tr.key,tr.status);
        }else{
            lastUpdates.remove(tr.key);lastStatuses.remove(tr.key);
        }
        try{notifications.notify(tr.key,TRANSFER_ID,n.build());}catch(SecurityException ignored){}
    }
}
