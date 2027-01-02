package io.dropbridge.app;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.widget.ArrayAdapter;
import android.widget.Spinner;
import android.media.AudioAttributes;
import android.media.SoundPool;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.Space;
import android.database.Cursor;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.PickVisualMediaRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.graphics.Insets;
import androidx.core.content.FileProvider;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.Result;
import com.google.zxing.client.result.ResultParser;
import com.google.zxing.client.result.ParsedResult;
import com.google.zxing.client.result.WifiParsedResult;
import com.google.zxing.qrcode.QRCodeWriter;
import com.journeyapps.barcodescanner.ScanContract;
import com.journeyapps.barcodescanner.ScanOptions;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Native Android room workspace. No HTML/WebView; networking and encryption are
 * delegated to RoomClient, private hotspot hosting to OfflineNetwork.
 * Android's clipboard is read only after a user action in the foreground.
 */
public class MainActivity extends AppCompatActivity implements RoomClient.Listener, OfflineNetwork.Listener {
    private static final String ONLINE = "https://dropbridge-6oq8.onrender.com";
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT, WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9]{4}");
    private static final Pattern PIN = Pattern.compile("[0-9]{4}");
    private static final int MAX_TEXT = 16000, MAX_FILES = 20;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private AppUpdates updates;
    private AppUpdates.Release availableUpdate;
    private File pendingUpdate;
    private String pendingUpdateVersion;
    private ActivityResultLauncher<Intent> installPermission;
    private boolean updateChecking, updateDownloading;
    private final ArrayList<RoomClient.Peer> peers = new ArrayList<>();
    private final ArrayList<RoomClient.JoinRequest> requests = new ArrayList<>();
    private final Map<String,Boolean> requestRemember=new LinkedHashMap<>();
    private final ArrayList<RoomClient.Remembered> remembered = new ArrayList<>();
    private final LinkedHashMap<String, RoomClient.Transfer> transfers = new LinkedHashMap<>();
    private final ArrayList<ChatLine> chats = new ArrayList<>();
    private final LinkedHashSet<String> selected = new LinkedHashSet<>();
    private final ArrayList<Uri> files = new ArrayList<>();
    // Shares obtained from the OS are kept distinct from existing normal drafts.
    private final Set<Uri> externalFiles=new LinkedHashSet<>();
    private List<String> pickerTargets=java.util.Collections.emptyList(), chatPickerTargets=java.util.Collections.emptyList();
    private String chatPickerScope="", directSharePeer="", pendingExternalPeer="";
    private long externalPeerGeneration;
    private boolean autoSendAttachments, pickerAutoArmed, chatPickerAutoArmed, awaitExternalHost;
    private final Set<String> sounded = new LinkedHashSet<>();

    private RoomSession session;
    private RoomClient client;
    private OfflineNetwork nearby;
    private SharedPreferences prefs;
    private Typeface regular, bold;
    private SoundPool sounds;
    private int pop;
    private boolean popReady = false;

    // UI-only state: no credentials, plaintext messages or file URIs are persisted.
    private boolean dark, enabledSound, inRoom, host, chatOpen, foreground;
    private TossTheme palette;
    private boolean wideLayout;
    private LinearLayout shell, rememberedSection;
    private static final int HOME_TAB=-1;
    private boolean autoAcceptFiles, autoAcceptJoins, autoTransfers, autoHostPending, expandedNearby, qrExpanded=true, expandedJoin, expandedOffline, nearbyVisible;
    private String mode="Normal", chatConversation="all";
    private TextView chatTargetView;
    private LinearLayout nearbyDeviceBox;
    private boolean scanningNearby, scanComplete, chatConversationTouched, externalTextReview,externalFileReview;
    private final Map<String,Integer> chatUnreadByConversation=new LinkedHashMap<>();
    private final Map<String,String> chatDrafts=new LinkedHashMap<>();
    private boolean notificationPermissionRequested;
    private final ArrayList<NearbyDiscovery.Device> discovered=new ArrayList<>();
    private String status = "Disconnected", detail = "", activeInvite = "";
    private String roomCode = "", roomPin = "", trustedPin = "", verification = "";
    private String displayName, base = ONLINE, shareDraft = "", chatDraft = "", inviteDraft = "", codeDraft = "", pinDraft = "";
    private String offlineStatus = "", hotspotSsid = "", hotspotPassword = "";
    private boolean rememberJoin = true, offlineHosting, hotspotJoining, openingRoom;
    private int tab = 1, chatUnread;
    private long shortExpiresAt;
    private Bitmap qrBitmap;
    private String qrValue = "";
    private Uri pendingSave;
    private List<ReceivedZip.Item> pendingZip;
    private boolean zipExporting;
    // SAF providers can be slow or fail on close. Bound work and protect the
    // original local copy while an export is pending, even across Activity recreation.
    private static final Set<Uri> exportingFiles=java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final java.util.concurrent.ThreadPoolExecutor fileExports=
        new java.util.concurrent.ThreadPoolExecutor(1,1,30,java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.ArrayBlockingQueue<>(4));
    private ActivityResultLauncher<String> zipPicker;
    private boolean transferRenderPending;

    private int bg, card, text, muted, line, primary, accent, outgoing, incoming, connection, success, danger;
    private LinearLayout root, body, peerBox, requestBox, trustBox, recipientBox, filesBox, transferBox, chatBox, connectionBox;
    private LinearLayout inviteBox, codeBox, statusBox, homeTrustBox, nearbyStatusBox;
    private TextView topStatus, roomStateView, roomCodeText, roomPinText, trustedPinText, chatBadge, devicesTab;
    private TextView nearbyStatusView, deviceIdView, clipboardStateView;
    private boolean clipboardSend, clipboardReceive, clipboardWords, clipboardWatching;
    private final Set<String> clipboardTargets=new LinkedHashSet<>();
    // Consent is tied to exact peer identity at the moment a direction is enabled.
    // A newly auto-selected peer cannot silently inherit an existing grant.
    private final Map<String,String> clipboardSendScope=new LinkedHashMap<>(),clipboardReceiveScope=new LinkedHashMap<>();
    private String clipboardDigest="",clipboardNote="";
    private final ClipboardManager.OnPrimaryClipChangedListener clipboardListener=this::onClipboardChanged;
    private ClipboardManager clipboardManager;
    private Button sendTextButton, sendClipboardButton, sendFilesButton, chatSendButton;
    private EditText nameInput, inviteInput, codeInput, pinInput, composer, chatComposer;
    private ScrollView scroll;
    private AlertDialog verificationDialog, storedDialog;
    private LinearLayout storedListBox;
    private final Set<Uri> pendingDiscards=new LinkedHashSet<>();
    private AlertDialog.Builder dialog(){
        int[] styles={R.style.Theme_DropBridge_Dialog_Light,R.style.Theme_DropBridge_Dialog_Dark,
            R.style.Theme_DropBridge_Dialog_Indigo,R.style.Theme_DropBridge_Dialog_Mint,
            R.style.Theme_DropBridge_Dialog_Sunset,R.style.Theme_DropBridge_Dialog_Mono};
        return new AlertDialog.Builder(this,styles[TossTheme.index(palette.id,dark)]);
    }
    private ActivityResultLauncher<ScanOptions> scan;
    private ActivityResultLauncher<String[]> filePicker, chatFilePicker;
    private ActivityResultLauncher<PickVisualMediaRequest> mediaPicker, chatMediaPicker;
    private ActivityResultLauncher<String> savePicker;
    private ActivityResultLauncher<Uri> folderPicker;
    private boolean lanFirst=true;
    // Preference for the next room only. Never tear down an active session.
    private String connectionPreference="auto";
    private boolean rememberedExpanded=false;
    private final Set<String> historySeenThisRoom=new LinkedHashSet<>();
    private LinearLayout rememberedHomeBox;

    private final ArrayList<String> autoLanCandidates=new ArrayList<>();
    private int autoLanIndex;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("dropbridge-ui", MODE_PRIVATE);
        palette = TossTheme.of(prefs.getString("theme", null),prefs.getBoolean("dark", false));
        dark = palette.dark;
        enabledSound = prefs.getBoolean("sounds", true);
        rememberJoin = prefs.getBoolean("rememberJoin", true);
        autoAcceptFiles=prefs.getBoolean("autoAcceptFiles",true);autoSendAttachments=prefs.getBoolean("autoSendAttachments",false);
        autoAcceptJoins=prefs.getBoolean("autoAcceptJoins",true);autoTransfers=prefs.getBoolean("autoTransfers",true);
        lanFirst=prefs.getBoolean("lanFirst",true);
        connectionPreference=prefs.getString("connectionPreference",lanFirst?"auto":"online");
        if(!java.util.Arrays.asList("auto","online","host","join").contains(connectionPreference))connectionPreference="auto";
        lanFirst=!"online".equals(connectionPreference);
        mode=prefs.getString("mode","Normal");
        if(!java.util.Arrays.asList("Normal","Chat","Clipboard").contains(mode))mode="Normal";
        try {
            regular = Typeface.createFromAsset(getAssets(), "fonts/Poppins-Regular.ttf");
            bold = Typeface.createFromAsset(getAssets(), "fonts/Poppins-Bold.ttf");
        } catch (Exception e) {
            regular = Typeface.create("sans-serif", Typeface.NORMAL);
            bold = Typeface.create("sans-serif", Typeface.BOLD);
        }
        displayName = prefs.getString("name", null);
        if(displayName==null||trimName(displayName).isEmpty()){displayName=defaultDeviceName();prefs.edit().putString("name",displayName).apply();}
        registerLaunchers();
        updates=new AppUpdates(this);
        long last=prefs.getLong("lastUpdateCheck",0);
        if(System.currentTimeMillis()-last>24L*3600*1000)ui.postDelayed(()->checkAppUpdates(true),3000);
        session = RoomSession.get(this);
        nearby = session.nearby;
        client = session.client;
        client.setDeviceName(displayName);
        client.setAutoAcceptFiles(autoAcceptFiles);client.setAutoAcceptJoins(autoAcceptJoins);
        setupAudio();
        clipboardManager=(ClipboardManager)getSystemService(CLIPBOARD_SERVICE);
        colors();
        render();
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (chatOpen) { chatOpen = false; tab=0; render(); }
                else if (inRoom || busy()) askLeave();
                else finish();
            }
        });
        session.attach(this);
        // Keep the original Intent intact: ActivityScenario and Android use its
        // action/data to identify this Activity. A restored instance must not
        // replay an already handled share or invitation.
        if (state == null) onExternalIntent(getIntent());
    }

    private String defaultDeviceName() {
        String value = "";
        try { value = Settings.Global.getString(getContentResolver(), "device_name"); } catch (RuntimeException ignored) {}
        if (value == null || value.trim().isEmpty()) value = Build.MODEL;
        if (value == null || value.trim().isEmpty()) value = "Android phone";
        return trimName(value);
    }

    private static String trimName(String name) {
        String clean = name == null ? "" : name.trim();
        return clean.length() > 32 ? clean.substring(0, 32) : clean;
    }

    private void saveName() {
        String name = trimName(nameInput == null ? displayName : nameInput.getText().toString());
        displayName = name.isEmpty() ? defaultDeviceName() : name;
        prefs.edit().putString("name", displayName).apply();
        client.setDeviceName(displayName);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        onExternalIntent(intent);
    }
    @Override protected void onResume() { super.onResume(); foreground = true; if (client != null) client.refresh();if(nearby!=null&&inRoom&&host&&nearbyVisible)nearby.setNearbyVisible(true);syncClipboardWatcher(true);updateRoomNotification(); }
    @Override public void onWindowFocusChanged(boolean focused) { super.onWindowFocusChanged(focused);if(focused)syncClipboardWatcher(true);else{stopClipboardWatcher();refreshClipboardNote();} }
    @Override protected void onPause() { if(nameInput!=null&&client!=null)saveName();foreground = false;if(nearby!=null)nearby.setNearbyVisible(false);syncClipboardWatcher(false); super.onPause(); }
    @Override protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);stopClipboardWatcher();
        if (verificationDialog != null) verificationDialog.dismiss();
        if (session != null) session.detach(this);
        if (sounds != null) sounds.release();
        super.onDestroy();
    }
    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        // The room engine stays alive across resizing/rotation.
        render();
    }
    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(requestCode, permissions, grants);
        if (nearby != null) nearby.onRequestPermissionsResult(requestCode, permissions, grants);
        if(requestCode==9920)updateRoomNotification();
    }

    private void cancelRoomNotification(){
        // RoomSession owns the active room and its notifications, not the UI.
    }
    private void updateRoomNotification(){
        if(session==null||!session.active()||!inRoom||!foreground)return;
        session.ensureForeground();
        if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=android.content.pm.PackageManager.PERMISSION_GRANTED
            &&!prefs.getBoolean("askedTransferNotification",false)&&!notificationPermissionRequested){
            notificationPermissionRequested=true;
            prefs.edit().putBoolean("askedTransferNotification",true).apply();
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS},9920);
        }
    }
    void backgroundUnavailable(){
        if(foreground)notifyUser("Android could not start background room support. Keep DropBridge open, or reopen it and connect again.");
    }
    void restoreLocalNetwork(String origin,String ssid,String password,String progress,boolean starting){
        if(!safe(origin).isEmpty()||starting){
            offlineHosting=true;hotspotSsid=safe(ssid);hotspotPassword=safe(password);offlineStatus=safe(progress);
        }
    }
    private void registerLaunchers() {
        installPermission=registerForActivityResult(new ActivityResultContracts.StartActivityForResult(),result->{
            File file=pendingUpdate;String version=pendingUpdateVersion;pendingUpdate=null;pendingUpdateVersion=null;
            if(file!=null&&version!=null){
                if(getPackageManager().canRequestPackageInstalls())installVerifiedUpdate(file,version);
                else notifyUser("Install permission was not granted.");
            }
        });
        scan = registerForActivityResult(new ScanContract(), result -> {
            String value = result.getContents();
            if (value != null) handleScanned(value);
        });
        filePicker = registerForActivityResult(new ActivityResultContracts.OpenMultipleDocuments(),this::onPickedFiles);
        chatFilePicker = registerForActivityResult(new ActivityResultContracts.OpenMultipleDocuments(),this::onPickedChatFiles);
        folderPicker=registerForActivityResult(new ActivityResultContracts.OpenDocumentTree(), uri->{
            if(uri==null)return;
            try{
                getContentResolver().takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                prefs.edit().putString("saveTree",uri.toString()).putBoolean("customSave",true).apply();
                notifyUser("Custom save folder selected.");
            }catch(RuntimeException e){notifyUser("Folder permission was not granted. Always ask remains available.");}
        });
        savePicker = registerForActivityResult(new ActivityResultContracts.CreateDocument("application/octet-stream"), destination -> {
            final Uri source = pendingSave; pendingSave = null;
            if (destination != null && source != null) exportFile(source, destination);
        });
        zipPicker = registerForActivityResult(new ActivityResultContracts.CreateDocument("application/zip"), destination -> {
            List<ReceivedZip.Item> items=pendingZip;pendingZip=null;
            if(destination!=null&&items!=null&&!items.isEmpty())exportZip(items,destination);
            else if(destination!=null){
                try {android.provider.DocumentsContract.deleteDocument(getContentResolver(),destination);}catch(Exception ignored){}
                notifyUser("Selection expired. Tap Download all again.");
            }
            fillTransfers();fillStoredFiles(client.savedFiles());
        });
        // Android's system photo picker can surface local/gallery and supported cloud
        // media without broad storage permissions. Older devices use its SAF fallback.
        mediaPicker = registerForActivityResult(new ActivityResultContracts.PickMultipleVisualMedia(MAX_FILES),this::onPickedFiles);
        chatMediaPicker = registerForActivityResult(new ActivityResultContracts.PickMultipleVisualMedia(MAX_FILES),this::onPickedChatFiles);
    }

    private void onPickedFiles(List<Uri> values){
        boolean auto=pickerAutoArmed;
        pickerAutoArmed=false;
        if(values==null||values.isEmpty())return;
        ArrayList<Uri> chosen=new ArrayList<>();
        for(Uri uri:values){
            keepReadPermission(uri);
            if(queueFile(uri))chosen.add(uri);
        }
        if(inRoom&&auto&&autoSendAttachments&&AutomaticSendPolicy.sameTargets(pickerTargets,recipients())&&!chosen.isEmpty()){
            dispatchFiles(pickerTargets,chosen,false,false);return;
        }
        showQueuedFiles();
    }

    private void onPickedChatFiles(List<Uri> values){
        final boolean armed=chatPickerAutoArmed;
        chatPickerAutoArmed=false;
        if(values==null||values.isEmpty()||!inRoom)return;
        final ArrayList<String> targets=chatRecipients();
        if(targets.isEmpty()){notifyUser("Choose a connected device first.");return;}
        final ArrayList<Uri> chosen=new ArrayList<>(values.subList(0,Math.min(values.size(),MAX_FILES)));
        for(Uri uri:chosen)keepReadPermission(uri);
        final String scope=chatConversation;
        final boolean automatic=armed&&autoSendAttachments&&chatPickerScope.equals(scope)&&AutomaticSendPolicy.sameTargets(chatPickerTargets,targets);
        if(!chatPickerScope.equals(scope)||!AutomaticSendPolicy.sameTargets(chatPickerTargets,targets)){
            notifyUser("Conversation changed. Choose the files again.");return;
        }
        Runnable offer=()->{
            if(!scope.equals(chatConversation)||!AutomaticSendPolicy.sameTargets(targets,chatRecipients())){notifyUser("Conversation changed. Choose the files again.");return;}
            dispatchFiles(targets,chosen,true,"all".equals(scope));
        };
        if(automatic)offer.run();
        else dialog().setTitle("Offer "+chosen.size()+" file(s)?").setMessage("Send to "+chatTargetName()+". Receiver approval rules still apply.")
            .setPositiveButton("Send",(d,w)->offer.run()).setNegativeButton("Cancel",null).show();
    }

    private void setupAudio() {
        try {
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build();
            sounds = new SoundPool.Builder().setMaxStreams(2).setAudioAttributes(attrs).build();
            sounds.setOnLoadCompleteListener((pool,id,result) -> { if(result == 0) popReady = true; });
            pop = sounds.load(this, R.raw.pop, 1);
        } catch (RuntimeException e) { sounds = null; }
    }
    private void ping() {
        if (foreground && enabledSound && sounds != null && popReady)
            sounds.play(pop, .45f, .45f, 1, 0, 1f);
    }

    private void onExternalIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (RoomForegroundService.INBOX.equals(action)) {
            if(inRoom) switchTab(2);else showStoredFiles();
        } else if (Intent.ACTION_VIEW.equals(action) && intent.getData() != null) {
            String data = intent.getData().toString();
            if(data.contains("#join="))confirmExternalInvite(data);
            // A regular home-page URL is harmless; no unsolicited join.
        } else if (Intent.ACTION_SEND.equals(action)) {
            // Never auto-send an unrelated earlier queue with a newer OS share.
            externalFiles.clear();externalFileReview=false;awaitExternalHost=false;pendingExternalPeer="";externalPeerGeneration++;
            CharSequence message = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
            if (message != null) {shareDraft = message.toString();externalTextReview=true;}
            addSharedUri(intent.getParcelableExtra(Intent.EXTRA_STREAM));
            if (intent.getClipData() != null) addClipUris(intent.getClipData());
            shareIncoming();
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            externalFiles.clear();externalFileReview=false;awaitExternalHost=false;pendingExternalPeer="";externalPeerGeneration++;
            ArrayList<Uri> uris = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (uris != null) for (Uri uri : uris) addSharedUri(uri);
            if (intent.getClipData() != null) addClipUris(intent.getClipData());
            shareIncoming();
        }
        // Do not mutate the Activity's Intent. Recreation is handled by the
        // saved-state guard in onCreate; onNewIntent handles new deliveries.
    }
    private void addClipUris(ClipData clip) {
        for (int i = 0; i < clip.getItemCount(); i++) addSharedUri(clip.getItemAt(i).getUri());
    }
    private void addSharedUri(Uri uri) {
        if (uri != null && "content".equalsIgnoreCase(uri.getScheme())) {
            keepReadPermission(uri);
            if(queueFile(uri)||files.contains(uri)){externalFiles.add(uri);externalFileReview=true;}
        }
    }
    private void shareIncoming() {
        if (inRoom) {
            if(!files.isEmpty()||"Chat".equals(mode))setModeInternal("Normal"); tab = 1; chatOpen = false; render();
            if(!externalFiles.isEmpty()){
                if(!directSharePeer.isEmpty()&&hasReadyPeer(directSharePeer)&&AutomaticSendPolicy.sameTargets(java.util.Collections.singletonList(directSharePeer),recipients()))offerExternalTo(directSharePeer);
                else chooseExternalRecipient();
            }
        }
        else {
            render();
            if(!busy()&&(externalTextReview||externalFileReview))dialog().setTitle("Connect to the receiver")
                .setMessage("Shared files are ready. Scan the receiver’s DropBridge QR to offer the files as soon as the connection is approved. Shared text still requires Send.")
                .setPositiveButton("Scan receiver QR",(d,w)->openScanner())
                .setNeutralButton("Find nearby",(d,w)->scanNearby()).setNegativeButton("Later",null).show();
            else notifyUser("Share queued. Create or join a private room, then review the recipient.");
        }
    }

    private void colors() {
        dark=palette.dark;
        bg=palette.background;card=palette.paper;text=palette.text;muted=palette.muted;
        line=palette.edge;primary=palette.b;accent=palette.accent;
        outgoing=palette.a;incoming=palette.paper;connection=palette.a;success=palette.success;danger=palette.danger;
        Window window = getWindow();
        WindowCompat.setDecorFitsSystemWindows(window, false);
        window.setStatusBarColor(bg);
        window.setNavigationBarColor(bg);
        WindowCompat.getInsetsController(window, window.getDecorView()).setAppearanceLightStatusBars(!dark);
        WindowCompat.getInsetsController(window, window.getDecorView()).setAppearanceLightNavigationBars(!dark);
    }

    private int dp(float n) { return (int) (n * getResources().getDisplayMetrics().density + .5f); }
    private GradientDrawable shape(int color, float radius, int stroke) {
        GradientDrawable g = new GradientDrawable();g.setColor(color);g.setCornerRadius(dp(radius));
        g.setStroke(dp(2),stroke==0?line:stroke);return g;
    }
    /** Crisp offset shadow within allocated bounds; edge stays visible in Dark. */
    private Drawable block(int color,float radius,int offset){
        GradientDrawable rear=shape(palette.shadow,radius,palette.edge);
        GradientDrawable rim=shape(palette.outline,radius,palette.edge);
        GradientDrawable face=shape(color,radius,palette.outline);
        face.setStroke(dp(3),palette.outline);
        LayerDrawable layers=new LayerDrawable(new Drawable[]{rear,rim,face});
        layers.setLayerInset(0,dp(offset),dp(offset),0,0);
        layers.setLayerInset(1,0,0,dp(offset),dp(offset));
        int edge=dark?dp(1):0;
        layers.setLayerInset(2,edge,edge,dp(offset)+edge,dp(offset)+edge);
        return layers;
    }
    private int contentWidth(){
        int width=dp(getResources().getConfiguration().screenWidthDp)-(wideLayout?dp(154):0);
        return Math.max(dp(210),width);
    }
    private LinearLayout column() { LinearLayout v = new LinearLayout(this);v.setOrientation(LinearLayout.VERTICAL);return v; }
    private LinearLayout row() { LinearLayout v = new LinearLayout(this);v.setOrientation(LinearLayout.HORIZONTAL);v.setGravity(Gravity.CENTER_VERTICAL);return v; }
    private LinearLayout.LayoutParams lp(int w, int h) { return new LinearLayout.LayoutParams(w,h); }
    private void add(LinearLayout parent, View view) { parent.addView(view,lp(MATCH,WRAP)); }
    private void gap(LinearLayout parent, int size) { parent.addView(new Space(this),lp(MATCH,dp(size))); }
    private void weighted(LinearLayout parent, View child) { parent.addView(child,new LinearLayout.LayoutParams(0,WRAP,1)); }
    private TextView label(CharSequence value, int size, int color, boolean strong) {
        TextView v = new TextView(this);v.setText(value);v.setTextColor(color);v.setTextSize(size);v.setTypeface(strong?bold:regular);
        v.setIncludeFontPadding(false);v.setLineSpacing(dp(2),1f);return v;
    }
    private TextView muted(CharSequence value) { return label(value,12,muted,false); }
    private TextView heading(CharSequence value) { return label(value,20,text,true); }
    private LinearLayout panel() {
        LinearLayout v=column();v.setBackground(block(card,14,5));v.setPadding(dp(16),dp(16),dp(21),dp(21));return v;
    }
    private Button action(String title, boolean filled, Runnable run) {
        Button b = new Button(this); b.setAllCaps(false); b.setText(title); b.setTextSize(13); b.setTypeface(bold);
        int fill=filled?primary:card;
        if(title.startsWith("Approve")||title.startsWith("Accept")||title.equals("Send selected files")||title.equals("Copy invite link")||title.equals("Join with PIN")||title.equals("Join with code + PIN"))fill=palette.c;
        else if(title.equals("Receive directly")||title.equals("Send as clipboard")||title.equals("New room code and PIN"))fill=palette.d;
        else if(title.equals("Scan QR code")||title.equals("Scan receiver QR")||title.equals("Attach files")||title.equals("Photos / videos")||title.equals("Find nearby devices"))fill=palette.a;
        b.setTextColor(fill==card?text:palette.ink);
        b.setBackground(block(fill,12,3));
        b.setPadding(dp(10),dp(9),dp(13),dp(12));b.setMinimumHeight(dp(48));b.setMinHeight(dp(48));b.setMinWidth(0);
        b.setOnClickListener(v -> run.run());return b;
    }
    private ImageView settingsIcon(Runnable run,String description){
        ImageView icon=new ImageView(this);icon.setImageResource(R.drawable.ic_settings);
        icon.setColorFilter(text);icon.setPadding(dp(10),dp(10),dp(10),dp(10));
        icon.setBackground(block(card,11,3));icon.setPadding(dp(10),dp(10),dp(13),dp(13));icon.setContentDescription(description);icon.setFocusable(true);
        icon.setOnClickListener(v->run.run());return icon;
    }
    private Button destructive(String name,Runnable run) { Button b=action(name,false,run);b.setTextColor(danger);return b; }
    private void buttonEnabled(Button b,boolean value) { if(b!=null){b.setEnabled(value);b.setAlpha(value?1f:.42f);} }
    private EditText entry(String hint, String value, int input, int max) {
        EditText edit = new EditText(this);edit.setTypeface(regular);edit.setTextSize(15);edit.setTextColor(text);edit.setHintTextColor(muted);
        edit.setHint(hint); edit.setText(value == null ? "" : value);edit.setInputType(input);
        edit.setPadding(dp(13),dp(12),dp(13),dp(12));edit.setBackground(shape(card,12,line));edit.setMinHeight(dp(48));
        if (max > 0) edit.setFilters(new InputFilter[]{new InputFilter.LengthFilter(max)});
        return edit;
    }
    interface Changed { void change(String s); }
    private void watch(EditText edit, Changed changed) {
        edit.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s,int a,int count,int after) {}
            @Override public void onTextChanged(CharSequence s,int start,int before,int count){changed.change(s.toString());}
            @Override public void afterTextChanged(Editable s) {}
        });
    }
    private CheckBox check(String name,boolean checked) {
        CheckBox b = new CheckBox(this);b.setText(name);b.setTypeface(regular);b.setTextColor(text);
        b.setTextSize(12);b.setChecked(checked);
        b.setButtonTintList(android.content.res.ColorStateList.valueOf(dark?palette.c:palette.accent));
        b.setPadding(0,dp(5),0,dp(5));return b;
    }
    private void checkAppUpdates(boolean silent) {
        if(getPackageName().endsWith(".preview")){if(!silent)notifyUser("Preview builds do not install production updates.");return;}
        if(updates==null||updateChecking||isFinishing()||isDestroyed())return;
        updateChecking=true;
        updates.check((release,error)->ui.post(()->{
            updateChecking=false;
            if(isFinishing()||isDestroyed())return;
            if(error==null){
                availableUpdate=release;prefs.edit().putLong("lastUpdateCheck",System.currentTimeMillis()).apply();
                if(!silent)notifyUser(release==null?"You are on the latest stable version.":"Update "+release.version+" is available.");
                if(!inRoom&&!busy())render();
            }else if(!silent)notifyUser("Could not check for updates. Check your internet connection.");
        }));
    }
    private void offerAppUpdate() {
        if(inRoom||busy()){notifyUser("Leave the room before installing an update.");return;}
        if(availableUpdate==null){checkAppUpdates(false);return;}
        AppUpdates.Release release=availableUpdate;
        dialog().setTitle("DropBridge "+release.version)
            .setMessage("Download the official update in DropBridge? Android may ask you to confirm installation.")
            .setPositiveButton("Download update",(d,w)->downloadAppUpdate(release))
            .setNegativeButton("Cancel",null).show();
    }
    private void downloadAppUpdate(AppUpdates.Release release) {
        if(updateDownloading||inRoom||busy())return;
        updateDownloading=true;
        android.app.ProgressDialog progress=new android.app.ProgressDialog(this);
        progress.setTitle("Downloading update");progress.setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL);
        progress.setIndeterminate(true);progress.setCancelable(false);progress.show();
        final long[] last={0};
        updates.download(release,(n,total)->{
            long now=android.os.SystemClock.elapsedRealtime();
            if(now-last[0]<200&&n!=total)return;last[0]=now;
            ui.post(()->{if(!isFinishing()&&!isDestroyed()&&total>0){progress.setIndeterminate(false);progress.setMax(100);progress.setProgress((int)(100*n/total));}});
        },(file,error)->ui.post(()->{
            updateDownloading=false;
            if(isFinishing()||isDestroyed())return;
            if(progress.isShowing())progress.dismiss();
            if(error!=null){notifyUser("Update failed verification or download. Nothing was installed.");return;}
            if(inRoom||busy()){notifyUser("Update downloaded. Leave the room before installing.");return;}
            dialog().setTitle("Update verified").setMessage("Install DropBridge "+release.version+" now?")
                .setPositiveButton("Install",(d,w)->requestUpdateInstall(file,release.version))
                .setNegativeButton("Later",null).show();
        }));
    }
    private void requestUpdateInstall(File file,String version) {
        if(inRoom||busy()){notifyUser("Leave the room before installing.");return;}
        if(!getPackageManager().canRequestPackageInstalls()){
            pendingUpdate=file;pendingUpdateVersion=version;
            try{installPermission.launch(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:"+getPackageName())));}
            catch(RuntimeException e){pendingUpdate=null;pendingUpdateVersion=null;notifyUser("Unable to open install permission settings.");}
        }else installVerifiedUpdate(file,version);
    }
    private void installVerifiedUpdate(File file,String version) {
        if(inRoom||busy()){notifyUser("Leave the room before installing.");return;}
        try{startActivity(updates.installIntent(file,version));}
        catch(Exception e){notifyUser("Update could not be verified or installed.");}
    }
    private void notifyUser(String message) {
        if (message != null && !message.isEmpty() && !isFinishing()) Toast.makeText(this,message,Toast.LENGTH_SHORT).show();
    }
    private String safe(String value) { return value == null ? "" : value; }
    private boolean busy() { return !inRoom && !"Disconnected".equalsIgnoreCase(status); }

    private void render() {
        colors();
        // Reset references to dynamic panels, preventing updates from targeting detached views.
        peerBox=requestBox=trustBox=recipientBox=filesBox=transferBox=chatBox=connectionBox=null;
        inviteBox=codeBox=statusBox=homeTrustBox=nearbyStatusBox=null;
        topStatus=roomStateView=roomCodeText=roomPinText=trustedPinText=chatBadge=devicesTab=nearbyStatusView=deviceIdView=clipboardStateView=chatTargetView=null;
        nearbyDeviceBox=null;
        composer=chatComposer=nameInput=inviteInput=codeInput=pinInput=null;
        sendTextButton=sendClipboardButton=sendFilesButton=chatSendButton=null;
        wideLayout=getResources().getConfiguration().screenWidthDp>=720;
        shell=wideLayout?row():column();shell.setGravity(Gravity.TOP);shell.setBackgroundColor(bg);
        root=column();root.setBackgroundColor(bg);rememberedSection=null;
        ViewCompat.setOnApplyWindowInsetsListener(shell,(view,insets)->{
            Insets bars=insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            Insets keyboard=insets.getInsets(WindowInsetsCompat.Type.ime());
            view.setPadding(bars.left,bars.top,bars.right,Math.max(bars.bottom,keyboard.bottom));return insets;
        });
        shell.setClipChildren(false);shell.setClipToPadding(false);setContentView(shell);ViewCompat.requestApplyInsets(shell);
        if(wideLayout){shell.addView(makeTabs(),lp(dp(154),MATCH));shell.addView(root,new LinearLayout.LayoutParams(0,MATCH,1));}
        else shell.addView(root,new LinearLayout.LayoutParams(MATCH,0,1));
        add(root, makeHeader());
        if(inRoom && !chatOpen) add(root,makeConnection());
        scroll=new ScrollView(this);scroll.setFillViewport(false);
        body=column(); body.setPadding(dp(13),dp(5),dp(13),dp(22));
        scroll.addView(body,new ScrollView.LayoutParams(MATCH,WRAP));
        root.addView(scroll,new LinearLayout.LayoutParams(MATCH,0,1));
        if(!inRoom) renderHome();
        else if(chatOpen) renderChatScreen();
        else if(tab==HOME_TAB) { /* Status only; the room and drafts remain untouched. */ }
        else if(tab==0) renderDevices();
        else if(tab==2) renderTransfers();
        else renderSend();
        add(body,label("Credits to KKM with Chiku",10,muted,false));
        if(!wideLayout)add(shell,makeTabs());
        updateActions();
    }

    private LinearLayout makeHeader() {
        LinearLayout header=column();header.setPadding(dp(15),dp(11),dp(15),dp(8));
        LinearLayout top=row();
        if(!inRoom) {
            ImageView icon=new ImageView(this);icon.setImageResource(R.mipmap.ic_launcher);
            icon.setContentDescription("DropBridge logo");top.addView(icon,lp(dp(40),dp(40)));
        }
        LinearLayout titles=column();titles.setPadding(dp(!inRoom?9:0),0,0,0);
        TextView brand=label(chatOpen?"Chat":inRoom?"Private room":"DropBridge",23,text,true);
        brand.setSingleLine(true);brand.setHorizontallyScrolling(false);brand.setEllipsize(android.text.TextUtils.TruncateAt.END);
        androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(brand,12,23,1,android.util.TypedValue.COMPLEX_UNIT_SP);
        add(titles,brand);
        topStatus=muted(inRoom?statusText():displayName+" · "+statusText());topStatus.setSingleLine(true);topStatus.setEllipsize(android.text.TextUtils.TruncateAt.END);add(titles,topStatus);
        top.addView(titles,new LinearLayout.LayoutParams(0,WRAP,1));
        if(!(inRoom&&tab==HOME_TAB&&!chatOpen)){
            Button modeButton=action(mode+" ▾",false,this::showModePicker);modeButton.setContentDescription("Switch app mode");top.addView(modeButton);space(top,5);
            top.addView(settingsIcon(inRoom?this::showRoomMenu:this::showSettings,inRoom?"Settings and room menu":"Settings"),lp(dp(48),dp(48)));
            space(top,3);ImageView guide=settingsIcon(this::showFeatureGuide,"Open feature guide");
            guide.setImageResource(R.drawable.ic_guide);
            top.addView(guide,lp(dp(46),dp(48)));
        }
        add(header,top);
        if(!chatOpen){
            LinearLayout tip=column();
            TextView hint=label("For best speed on the same Wi-Fi, use LAN.",11,text,false);add(tip,hint);
            gap(tip,5);LinearLayout controls=row();
            Button connection=action("Connection · "+connectionLabel()+" ▾",false,()->{});
            connection.setContentDescription("Connection mode");connection.setOnClickListener(v->showConnectionMenu(v));
            weighted(controls,connection);space(controls,7);
            Button apply=action("host".equals(connectionPreference)?"Switch to Auto":"Use LAN",false,()->{
                setConnectionPreference("host".equals(connectionPreference)?"auto":"host");
                notifyUser("Connection preference saved for the next room.");render();
            });apply.setContentDescription("Apply LAN preference");weighted(controls,apply);add(tip,controls);add(header,tip);
        }
        return header;
    }
    private String connectionLabel(){
        switch(connectionPreference){case "online":return "Online";case "host":return "Host LAN";case "join":return "Join LAN";default:return "Auto";}
    }
    private void setConnectionPreference(String value){
        if(!java.util.Arrays.asList("auto","online","host","join").contains(value))return;
        connectionPreference=value;lanFirst=!"online".equals(value);
        prefs.edit().putString("connectionPreference",value).putBoolean("lanFirst",lanFirst).apply();
    }
    private void showConnectionMenu(View anchor){
        LinearLayout options=column();options.setPadding(dp(8),dp(8),dp(12),dp(12));options.setBackground(block(card,14,4));
        android.widget.PopupWindow popup=new android.widget.PopupWindow(options,Math.min(dp(280),getResources().getDisplayMetrics().widthPixels-dp(32)),WRAP,true);
        popup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));popup.setOutsideTouchable(true);popup.setElevation(dp(5));
        String[] values={"auto","online","host","join"};
        String[] labels={"Auto · LAN first, online fallback","Online · remote devices","Host offline LAN","Join offline LAN"};
        for(int i=0;i<values.length;i++){
            final String value=values[i];
            add(options,action((value.equals(connectionPreference)?"✓ ":"")+labels[i],false,()->{
                popup.dismiss();setConnectionPreference(value);render();
                notifyUser(inRoom?"Saved for the next room. Current room stays connected.":"Connection mode saved.");
            }));gap(options,5);
        }
        popup.showAsDropDown(anchor);
    }
    private void setModeInternal(String next){mode=next;prefs.edit().putString("mode",mode).apply();}
    private void showModePicker() {
        String[] names={"Normal","Chat","Clipboard"};
        dialog().setTitle("Choose mode").setSingleChoiceItems(names,java.util.Arrays.asList(names).indexOf(mode),(d,index)->{
            d.dismiss();setModeInternal(names[index]);hideKeyboard();
            chatOpen=inRoom&&"Chat".equals(mode);tab=1;render();
        }).setNegativeButton("Cancel",null).show();
    }
    private void showRoomMenu(){
        ArrayList<String> labels=new ArrayList<>();ArrayList<Runnable> actions=new ArrayList<>();
        labels.add("Settings");actions.add(this::showSettings);
        if(inRoom){labels.add("Devices and invitation");actions.add(()->switchTab(0));
            labels.add("Inbox / transfers");actions.add(()->switchTab(2));
            labels.add("Chat"+(chatUnread>0?" ("+chatUnread+")":""));actions.add(()->{chatOpen=true;chatUnread=0;render();});
            labels.add("Send text / files");actions.add(()->{if("Chat".equals(mode))setModeInternal("Normal");switchTab(1);});
            labels.add("Leave room");actions.add(this::askLeave);}
        else {labels.add("Received files");actions.add(this::showStoredFiles);}
        dialog().setTitle("DropBridge").setItems(labels.toArray(new String[0]),(d,i)->actions.get(i).run()).setNegativeButton("Cancel",null).show();
    }
    private void space(LinearLayout r,int width) { r.addView(new Space(this),lp(dp(width),1)); }
    private LinearLayout makeConnection() {
        LinearLayout outer=column();outer.setPadding(dp(13),0,dp(13),dp(10));
        connectionBox=row();connectionBox.setPadding(dp(13),dp(12),dp(13),dp(12));
        connectionBox.setBackground(block(connection,14,5));connectionBox.setPadding(dp(10),dp(11),dp(15),dp(16));
        add(outer,connectionBox);fillConnection();
        return outer;
    }
    private boolean onlineState() { return "Connected".equalsIgnoreCase(status); }
    private void fillConnection() {
        if(connectionBox==null)return;
        connectionBox.removeAllViews();
        LinearLayout own=column();add(own,label(displayName,13,palette.ink,true));add(own,label(host?"You, host":"You",10,0xff27313a,false));
        roomStateView=label(statusText(),10,onlineState()?0xff14532d:palette.ink,false);
        add(own,roomStateView);weighted(connectionBox,own);
        TextView pipe=label("┄",14,palette.ink,true);connectionBox.addView(pipe);
        List<RoomClient.Peer> ready=readyPeers();
        TextView token=label(onlineState()&&!ready.isEmpty()?"Encrypted":"Private",11,palette.ink,true);
        token.setGravity(Gravity.CENTER);token.setPadding(dp(7),dp(7),dp(7),dp(7));token.setBackground(shape(palette.d,14,palette.outline));
        connectionBox.addView(token);
        TextView pipe2=label("┄",14,palette.ink,true);connectionBox.addView(pipe2);
        LinearLayout other=column();
        String peerLabel=ready.isEmpty()?"Waiting for a device":ready.size()==1?ready.get(0).name:ready.size()+" connected devices";
        add(other,label(peerLabel,13,palette.ink,true));
        add(other,label(ready.isEmpty()?"Invite a device":ready.size()==1&&isRemembered(ready.get(0))?"Remembered device":"Verified connection",10,0xff27313a,false));
        weighted(connectionBox,other);
    }
    private LinearLayout makeTabs() {
        LinearLayout nav=wideLayout?column():row();nav.setBackgroundColor(palette.nav);
        nav.setPadding(dp(6),dp(7),dp(6),dp(7));
        nav.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout left=wideLayout?nav:row(),right=wideLayout?nav:row();
        if(!wideLayout){
            // A separate circular button crosses the bar edge; its icon never
            // crosses the circle boundary. Reserve space for the floating action.
            nav.setClipChildren(false);nav.setClipToPadding(false);
            left.setGravity(Gravity.CENTER_VERTICAL);right.setGravity(Gravity.CENTER_VERTICAL);
            nav.addView(left,new LinearLayout.LayoutParams(0,WRAP,1));
            LinearLayout.LayoutParams scanParams=lp(dp(66),dp(66));
            scanParams.topMargin=-dp(20);scanParams.leftMargin=dp(3);scanParams.rightMargin=dp(3);
            nav.addView(scannerShortcut(),scanParams);
            nav.addView(right,new LinearLayout.LayoutParams(0,WRAP,1));
        }
        String[] titles={"Home","Send","Chat","Transfers","Devices"};
        int active=!inRoom||tab==HOME_TAB&&!chatOpen?0:chatOpen?2:tab==0?4:tab==2?3:1;
        for(int i=0;i<titles.length;i++){
            final int dest=i;String title=titles[i];
            if(i==2&&chatUnread>0&&!chatOpen)title+=" ("+chatUnread+")";
            if(i==4&&!requests.isEmpty())title+=" ("+requests.size()+")";
            Button button=action(title,false,()->navigate(dest));button.setContentDescription(titles[i]+" navigation");
            button.setTextSize(wideLayout?13:11);button.setAllCaps(false);button.setSingleLine(true);
            androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(button,9,wideLayout?13:11,1,android.util.TypedValue.COMPLEX_UNIT_SP);
            button.setPadding(dp(2),dp(5),dp(2),dp(5));button.setMinHeight(dp(48));
            button.setBackground(shape(i==active?palette.d:palette.nav,10,palette.nav));
            button.setTextColor(i==active?palette.ink:0xfffff7d6);button.setSelected(i==active);
            buttonEnabled(button,inRoom||i==0||i==3||i==4);
            if(i==4)devicesTab=button;if(i==2)chatBadge=button;
            if(wideLayout){add(nav,button);gap(nav,6);if(i==2){add(nav,scannerShortcut());gap(nav,6);}}
            else weighted(i<3?left:right,button);
        }
        return nav;
    }
    private Button scannerShortcut(){
        Button scanner=action("",true,this::openScanner);
        scanner.setContentDescription("Scan QR code");scanner.setText("");scanner.setMinWidth(0);scanner.setMinHeight(0);
        scanner.setBackground(shape(palette.a,100, palette.outline));
        scanner.setPadding(dp(19),dp(19),dp(19),dp(19));scanner.setGravity(Gravity.CENTER);
        Drawable scanIcon=androidx.core.content.ContextCompat.getDrawable(this,R.drawable.ic_scan_qr);
        if(scanIcon!=null){scanIcon=scanIcon.mutate();scanIcon.setTint(palette.ink);scanIcon.setBounds(0,0,dp(27),dp(27));scanner.setCompoundDrawables(null,scanIcon,null,null);}
        buttonEnabled(scanner,!inRoom&&!busy());return scanner;
    }
    private void navigate(int destination){
        if(!inRoom){
            if(destination==0){hideKeyboard();if(scroll!=null)scroll.smoothScrollTo(0,0);}
            else if(destination==4){hideKeyboard();if(scroll!=null&&rememberedSection!=null)scroll.post(()->scroll.smoothScrollTo(0,rememberedSection.getTop()));}
            else if(destination==3)showStoredFiles();
            return;
        }
        if(destination==0)switchTab(HOME_TAB);
        else if(destination==1){if("Chat".equals(mode))setModeInternal("Normal");switchTab(1);}
        else if(destination==2){chatOpen=true;chatUnread=0;hideKeyboard();render();}
        else if(destination==3)switchTab(2);
        else if(destination==4)switchTab(0);
    }
    private void switchTab(int destination){tab=destination;chatOpen=destination==1&&"Chat".equals(mode);hideKeyboard();render();}
    private void hideKeyboard() {
        View v=getCurrentFocus();
        if(v!=null)((InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(v.getWindowToken(),0);
    }
    private String statusText() {
        if(inRoom && onlineState()) {
            if(client==null)return "Connected";
            List<RoomClient.Peer> ready=readyPeers();
            Set<String> routes=new LinkedHashSet<>();for(RoomClient.Peer peer:ready)routes.add(safe(client.route(peer)));
            if(routes.size()>1)return "Mixed routes";
            if(routes.size()==1)return routes.iterator().next();
            return safe(client.route());
        }
        return detail.isEmpty()?status:status+" · "+detail;
    }
    private ArrayList<RoomClient.Peer> readyPeers() {
        ArrayList<RoomClient.Peer> result=new ArrayList<>();
        if(!onlineState())return result;
        for(RoomClient.Peer p:peers)if(p.ready)result.add(p);return result;
    }

    private void renderHome() {
        if(busy()) {
            LinearLayout waiting=panel();add(waiting,heading("Connecting…"));add(waiting,muted(statusText()));
            gap(waiting,7);add(waiting,destructive("Cancel connection",this::leaveNow));add(body,waiting);gap(body,10);
        }
        if(!shareDraft.isEmpty()||!files.isEmpty()){
            LinearLayout queued=panel();add(queued,heading("Queued share"));gap(queued,6);
            add(queued,muted((shareDraft.isEmpty()?"":"Text ready. ")+files.size()+" file(s) ready to send after pairing."));
            if(!busy()){gap(queued,7);add(queued,action("Scan receiver QR",true,this::openScanner));}
            add(body,queued);gap(body,10);
        }
        if(availableUpdate!=null){
            LinearLayout update=panel();add(update,heading("Update available · "+availableUpdate.version));
            gap(update,6);add(update,action("Update DropBridge",true,this::offerAppUpdate));add(body,update);gap(body,10);
        }
        LinearLayout quick=panel();add(quick,heading("Connect a device"));gap(quick,7);
        add(quick,muted("Private rooms. No account needed."));gap(quick,13);
        Button create=action("join".equals(connectionPreference)?"Join offline LAN":"host".equals(connectionPreference)?"Host offline LAN":"Create room",true,this::startPreferredRoom);add(quick,create);buttonEnabled(create,!busy());
        gap(quick,9);Button receive=action("Receive directly",false,this::receiveDirectly);add(quick,receive);buttonEnabled(receive,!busy());
        gap(quick,6);Button options=action(expandedJoin?"Hide other join options ↑":"Other join options ↓",false,()->{expandedJoin=!expandedJoin;render();});add(quick,options);
        if(expandedJoin){
            gap(quick,7);Button online=action("Create online room",false,()->startRoom(ONLINE));add(quick,online);buttonEnabled(online,!busy());
            add(quick,muted("Use online for remote or browser-only guests."));
            gap(quick,9);inviteInput=entry("Paste invite link",inviteDraft,InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI,300);
            watch(inviteInput,v->inviteDraft=v);add(quick,inviteInput);gap(quick,6);
            Button linkButton=action("Join invitation",false,()->interpretInvite(inviteDraft));add(quick,linkButton);buttonEnabled(linkButton,!busy());
            gap(quick,8);LinearLayout codes=row();
            codeInput=entry("Room code",codeDraft,InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS,4);
            pinInput=entry("Private PIN",pinDraft,InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD,4);
            codeInput.setContentDescription("Room code");pinInput.setContentDescription("Private PIN");
            watch(codeInput,v->codeDraft=v);watch(pinInput,v->pinDraft=v);weighted(codes,codeInput);space(codes,7);weighted(codes,pinInput);add(quick,codes);
            gap(quick,6);Button shortButton=action("Join with code + PIN",false,()->joinWithCode(ONLINE));add(quick,shortButton);buttonEnabled(shortButton,!busy());
            add(quick,muted("Compare verification numbers before connecting."));
        }
        add(body,quick);gap(body,10);
        LinearLayout local=panel();
        add(local,action(expandedNearby?"Hide nearby & offline options ↑":"Nearby & offline options ↓",false,()->{expandedNearby=!expandedNearby;render();}));
        if(expandedNearby){
        gap(local,6);add(local,heading("Nearby devices"));gap(local,6);
        add(local,muted("Find a visible DropBridge device on the same private network."));gap(local,10);
        Button discover=action(scanningNearby?"Finding devices…":"Find nearby devices",true,this::scanNearby);add(local,discover);buttonEnabled(discover,!busy()&&!scanningNearby);
        nearbyDeviceBox=column();add(local,nearbyDeviceBox);fillNearbyDevices();
        gap(local,7);Button lan=action("Make this device visible",false,()->{nearbyVisible=true;chooseLanHost();});
        add(local,lan);buttonEnabled(lan,!busy()&&!offlineHosting);
        gap(local,7);add(local,action(expandedOffline?"Hide offline options ↑":"Other offline options ↓",false,()->{expandedOffline=!expandedOffline;render();}));
        if(expandedOffline){
            gap(local,7);Button hotspot=action("Create local hotspot room",false,()->{
                if(busy())return;saveName();offlineHosting=true;base=ONLINE;session.prepareOfflineHost();nearby.startHotspot();notifyUser("Starting hotspot…");
            });add(local,hotspot);buttonEnabled(hotspot,!busy()&&!offlineHosting);
            gap(local,7);Button hostLan=action("Host on current Wi-Fi / LAN",false,()->{nearbyVisible=false;chooseLanHost();});add(local,hostLan);buttonEnabled(hostLan,!busy()&&!offlineHosting);
            gap(local,7);Button hotspotJoin=action("Join hotspot with Wi-Fi password",false,this::joinHotspotDialog);add(local,hotspotJoin);buttonEnabled(hotspotJoin,!busy()&&!offlineHosting);
            gap(local,7);add(local,action("Open Wi-Fi settings",false,()->nearby.openWifiSettings()));
            gap(local,7);Button lanJoin=action("Join private LAN with code + PIN",false,this::privateJoinDialog);add(local,lanJoin);buttonEnabled(lanJoin,!busy());
        }
        nearbyStatusView=muted(offlineStatus);add(local,nearbyStatusView);
        if((offlineHosting||hotspotJoining)&&!inRoom)add(local,destructive("Stop local network",()->{offlineHosting=hotspotJoining=nearbyVisible=false;session.endRoom();status="Disconnected";offlineStatus="";render();}));
        }
        add(body,local);gap(body,10);
        LinearLayout trusted=panel();rememberedSection=trusted;
        Button toggle=action("Remembered devices "+(rememberedExpanded?"↑":"↓"),false,()->{rememberedExpanded=!rememberedExpanded;render();});
        toggle.setContentDescription("Toggle remembered devices");add(trusted,toggle);
        homeTrustBox=column();if(rememberedExpanded){gap(trusted,8);add(trusted,homeTrustBox);fillRemembered(homeTrustBox,true);}
        add(body,trusted);
    }
    private void receiveDirectly(){
        if(!inRoom&&!busy())startPreferredRoom();
    }
    private void scanNearby(){
        if(busy()||scanningNearby||inRoom)return;
        scanningNearby=true;scanComplete=false;discovered.clear();render();
        NearbyDiscovery.scan(this,devices->{scanningNearby=false;scanComplete=true;discovered.clear();discovered.addAll(devices);if(!inRoom&&!isFinishing()&&!isDestroyed())render();},
            reason->{scanningNearby=false;scanComplete=true;notifyUser(reason);if(!inRoom&&!isFinishing()&&!isDestroyed())render();});
    }
    private void fillNearbyDevices(){
        if(nearbyDeviceBox==null)return;nearbyDeviceBox.removeAllViews();
        if(scanningNearby){add(nearbyDeviceBox,muted("Looking on the local network…"));return;}
        if(scanComplete&&discovered.isEmpty())add(nearbyDeviceBox,muted("No visible devices found. Open DropBridge on the other device and make it visible."));
        else if(!discovered.isEmpty())add(nearbyDeviceBox,muted("Verify the selected device before connecting."));
        for(NearbyDiscovery.Device device:discovered){gap(nearbyDeviceBox,5);Button join=action(device.name+" · Connect",false,()->{
            if(busy()||inRoom)return;saveName();awaitExternalHost=!externalFiles.isEmpty();openingRoom=true;status="Connecting";detail="";base=device.baseUrl();render();
            session.prepareRoom();client.joinNearby(base,device.ticket,displayName,rememberJoin);
        });add(nearbyDeviceBox,join);buttonEnabled(join,!busy());}
    }
    private void startPreferredRoom() {
        if(busy()||offlineHosting)return;
        if("online".equals(connectionPreference)){startRoom(ONLINE);return;}
        if("host".equals(connectionPreference)){chooseLanHost();return;}
        if("join".equals(connectionPreference)){privateJoinDialog();return;}
        autoLanCandidates.clear();autoLanIndex=0;
        for(String address:nearby.availableAddresses())if(!address.startsWith("169.254."))autoLanCandidates.add(address);
        if(autoLanCandidates.isEmpty()){startRoom(ONLINE);return;}
        saveName();tryNextLan();
    }
    private void tryNextLan(){
        if(autoLanIndex>=autoLanCandidates.size()){
            autoHostPending=false;offlineHosting=false;status="Disconnected";detail="";
            notifyUser("LAN unavailable. Opening online room.");startRoom(ONLINE);return;
        }
        autoHostPending=true;offlineHosting=true;status="Connecting";detail="Checking private LAN";render();
        session.prepareOfflineHost();nearby.hostOnLan(autoLanCandidates.get(autoLanIndex++));
    }
    boolean tryAutoOnlineFallback(String message) {
        if(!autoHostPending)return false;
        // Try every active private interface before falling back. A failed
        // Wi-Fi/USB bind must not prevent a usable second LAN interface.
        ui.post(()->{if(!inRoom&&autoHostPending)tryNextLan();});
        return true;
    }
    private void startRoom(String origin) {
        if(busy())return;saveName();awaitExternalHost=false;base=origin;offlineHosting=!ONLINE.equals(origin);
        openingRoom=true;status="Connecting";detail="";render();session.prepareRoom();client.create(origin,displayName);
    }
    private void confirmExternalInvite(String value) {
        if(inRoom||busy()){notifyUser("Leave the current room before joining another.");return;}
        LinearLayout fields=column();fields.setPadding(dp(20),dp(8),dp(20),dp(10));
        add(fields,muted("Join the private invitation you opened. DropBridge will verify the room and wait for approval if needed."));
        CheckBox remember=check("Allow approved devices to remember this phone.",rememberJoin);add(fields,remember);
        dialog().setTitle("Join DropBridge invitation").setView(fields)
            .setPositiveButton("Join",(d,w)->{rememberJoin=remember.isChecked();prefs.edit().putBoolean("rememberJoin",rememberJoin).apply();interpretInvite(value);})
            .setNegativeButton("Cancel",null).show();
    }
    private void interpretInvite(String value) {interpretInvite(value,false);}
    private void interpretInvite(String value,boolean fromScanner) {
        if(inRoom||busy()){notifyUser("Leave the current room before joining another.");return;}
        value=safe(value).trim();
        if(!value.contains("#join=")&&value.length()!=22) { notifyUser("Scan or paste a complete DropBridge invitation.");return; }
        saveName();awaitExternalHost=fromScanner&&!externalFiles.isEmpty();inviteDraft=value;openingRoom=true;status="Connecting";detail="";render();session.prepareRoom();client.join(value,displayName,rememberJoin);
    }
    private void joinWithCode(String origin) {
        if(busy())return;
        String code=codeDraft.trim().toUpperCase(Locale.US), pin=pinDraft.trim();
        if(!CODE.matcher(code).matches()||!PIN.matcher(pin).matches()){notifyUser("Enter the 4-character code and 4-digit PIN.");return;}
        saveName();awaitExternalHost=false;openingRoom=true;status="Connecting";detail="";base=origin;render();
        session.prepareRoom();client.joinShort(origin,code,pin,displayName,rememberJoin);
    }
    private void openScanner() {
        if(busy()||inRoom)return;saveName();
        ScanOptions options=new ScanOptions();
        options.setCaptureActivity(PortraitCaptureActivity.class);
        options.setDesiredBarcodeFormats(ScanOptions.QR_CODE);options.setPrompt("Scan the DropBridge invitation QR");
        options.setBeepEnabled(false);options.setBarcodeImageEnabled(false);options.setOrientationLocked(true);
        scan.launch(options);
    }

    private void handleScanned(String content) {
        if(content.startsWith("WIFI:")){
            try{
                ParsedResult result=ResultParser.parseResult(new Result(content,null,null,BarcodeFormat.QR_CODE));
                if(result instanceof WifiParsedResult){
                    WifiParsedResult wifi=(WifiParsedResult)result;
                    String auth=safe(wifi.getNetworkEncryption());
                    if(!auth.equals("WPA")&&!auth.equals("WPA2")){notifyUser("Use a password-protected DropBridge hotspot.");return;}
                    String ssid=wifi.getSsid(),password=wifi.getPassword();
                    if(safe(ssid).isEmpty()||safe(password).isEmpty()){notifyUser("Wi-Fi QR is missing its network name or password.");return;}
                    dialog().setTitle("Join nearby hotspot?")
                        .setMessage("Android will ask to connect to "+ssid+". Only join a network you recognize. Then scan the room invitation QR.")
                        .setPositiveButton("Join Wi-Fi",(d,w)->beginHotspotJoin(ssid,password)).setNegativeButton("Cancel",null).show();
                    return;
                }
            }catch(RuntimeException ignored){}
            notifyUser("This Wi-Fi QR could not be read.");return;
        }
        interpretInvite(content,true);
    }
    private void joinHotspotDialog() {
        if(busy()||offlineHosting)return;
        LinearLayout fields=column();fields.setPadding(dp(20),dp(8),dp(20),dp(10));
        add(fields,muted("Android will ask to join this nearby private network. Then scan the host's DropBridge room QR."));
        EditText ssid=entry("Wi-Fi network name","",InputType.TYPE_CLASS_TEXT,32);
        EditText password=entry("Wi-Fi password","",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD,63);
        add(fields,ssid);gap(fields,7);add(fields,password);
        AlertDialog d=dialog().setTitle("Join private hotspot").setView(fields).setPositiveButton("Connect",null).setNegativeButton("Cancel",null).create();
        d.setOnShowListener(v->d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(w->{
            String net=ssid.getText().toString(),pass=password.getText().toString();
            if(net.isEmpty()||pass.length()<8||pass.length()>63){notifyUser("Enter the network name and its Wi-Fi password.");return;}
            d.dismiss();beginHotspotJoin(net,pass);
        }));d.show();
    }
    private void beginHotspotJoin(String ssid,String password){
        hotspotJoining=true;nearby.joinHotspot(ssid,password);
        render();
    }
    private static String wifiEscape(String value){
        StringBuilder out=new StringBuilder();
        for(int i=0;i<value.length();i++){
            char c=value.charAt(i);
            if(c==92||c==59||c==58||c==44||c==34)out.append((char)92);
            out.append(c);
        }
        return out.toString();
    }
    private void showWifiQr(){
        if(hotspotSsid.isEmpty()||hotspotPassword.isEmpty())return;
        try {
            String payload="WIFI:T:WPA;S:"+wifiEscape(hotspotSsid)+";P:"+wifiEscape(hotspotPassword)+";;";
            ImageView view=new ImageView(this);view.setImageBitmap(makeQr(payload));view.setContentDescription("Private hotspot Wi-Fi pairing QR");
            view.setPadding(dp(16),dp(16),dp(16),dp(16));view.setBackgroundColor(Color.WHITE);view.setAdjustViewBounds(true);
            dialog().setTitle("Connect to Wi-Fi first").setMessage("Scan this Wi-Fi QR on the nearby phone. After connecting, scan the separate DropBridge invitation QR.").setView(view).setPositiveButton("Done",null).show();
        }catch(Exception e){notifyUser("Wi-Fi QR unavailable. Use the shown name and password.");}
    }

    private void chooseLanHost() {
        if(busy()||offlineHosting)return;
        List<String> available=nearby.availableAddresses();
        if(available.isEmpty()){notifyUser("Connect to a private Wi-Fi network first, or create a hotspot.");return;}
        dialog().setTitle("Choose private network")
                .setItems(available.toArray(new String[0]),(dialog,which)->{
            saveName();offlineHosting=true;session.prepareOfflineHost();nearby.hostOnLan(available.get(which));
        }).setNegativeButton("Cancel",null).show();
    }
    private void privateJoinDialog() {
        if(busy())return;
        LinearLayout fields=column();fields.setPadding(dp(20),dp(8),dp(20),dp(10));
        add(fields,muted("Connect to the host's private Wi-Fi first."));
        EditText address=entry("Host IP, e.g. 192.168.43.1","",InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI,64);
        add(fields,address);gap(fields,7);
        EditText code=entry("Room code",codeDraft,InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS,4);
        EditText pin=entry("Private PIN",pinDraft,InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD,4);
        add(fields,code);gap(fields,7);add(fields,pin);
        AlertDialog d=dialog().setTitle("Join offline LAN").setView(fields).setPositiveButton("Join",null).setNegativeButton("Cancel",null).create();
        d.setOnShowListener(v->d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(w->{
            String ip=address.getText().toString().trim();
            // Do not allow arbitrary public addresses or arbitrary URL schemes.
            if(!privateIp(ip)){address.setError("Enter a private IPv4 address");return;}
            String c=code.getText().toString().trim(),p=pin.getText().toString().trim();
            if(!CODE.matcher(c).matches()||!PIN.matcher(p).matches()){notifyUser("Room code and PIN are required.");return;}
            codeDraft=c;pinDraft=p;d.dismiss();joinWithCode("http://"+ip+":8766");
        }));d.show();
    }
    private static boolean privateIp(String ip) {
        try {
            String[] a=ip.split("\\.",-1);if(a.length!=4)return false;int[] v=new int[4];
            for(int i=0;i<4;i++){if(!a[i].matches("[0-9]{1,3}"))return false;v[i]=Integer.parseInt(a[i]);if(v[i]>255)return false;}
            return v[3]!=0&&v[3]!=255&&(v[0]==10||(v[0]==172&&v[1]>=16&&v[1]<=31)||(v[0]==192&&v[1]==168)||(v[0]==169&&v[1]==254));
        }catch(RuntimeException e){return false;}
    }

    private void showTossSheet(String title,View content,String primaryTitle,Runnable primaryAction,String extraTitle,Runnable extraAction){
        android.app.Dialog sheet=new android.app.Dialog(this);
        sheet.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout box=column();box.setBackground(block(card,18,5));box.setPadding(dp(14),dp(14),dp(19),dp(19));
        add(box,heading(title));gap(box,9);
        if(content.getParent()!=null)((ViewGroup)content.getParent()).removeView(content);
        box.addView(content,new LinearLayout.LayoutParams(MATCH,0,1));
        gap(box,10);LinearLayout actions=row();
        if(extraTitle!=null){weighted(actions,action(extraTitle,false,()->{sheet.dismiss();if(extraAction!=null)extraAction.run();}));space(actions,6);}
        if(primaryAction!=null){weighted(actions,action("Cancel",false,sheet::dismiss));space(actions,6);}
        weighted(actions,action(primaryTitle,true,()->{sheet.dismiss();if(primaryAction!=null)primaryAction.run();}));add(box,actions);
        sheet.setContentView(box);
        Window window=sheet.getWindow();if(window!=null){
            window.setBackgroundDrawableResource(android.R.color.transparent);
            int width=Math.min(getResources().getDisplayMetrics().widthPixels-dp(28),dp(520));
            int height=Math.min(getResources().getDisplayMetrics().heightPixels-dp(70),dp(650));
            window.setLayout(width,Math.max(dp(200),height));
        }
        sheet.show();
    }
    private void showDeviceHistory(){
        LinearLayout content=column();content.setPadding(dp(10),dp(7),dp(10),dp(7));
        org.json.JSONArray history;
        try{history=new org.json.JSONArray(prefs.getString("deviceHistory","[]"));}catch(Exception e){history=new org.json.JSONArray();}
        if(history.length()==0)add(content,muted("No verified connections recorded yet."));
        for(int i=0;i<history.length();i++){
            org.json.JSONObject entry=history.optJSONObject(i);if(entry==null)continue;
            LinearLayout item=column();item.setBackground(shape(incoming,11,0));item.setPadding(dp(11),dp(9),dp(11),dp(9));
            add(item,label(entry.optString("name","Device"),15,text,true));
            add(item,muted(java.text.DateFormat.getDateTimeInstance().format(new java.util.Date(entry.optLong("seen")))));
            String id=entry.optString("id");if(id.length()>12)add(item,muted("ID · "+id.substring(0,12)));
            add(content,item);gap(content,6);
        }
        ScrollView scroll=new ScrollView(this);scroll.addView(content);
        showTossSheet("Connection history",scroll,"Close",null,null,null);
    }
    private void recordDeviceHistory(List<RoomClient.Peer> list){
        org.json.JSONArray old;
        try{old=new org.json.JSONArray(prefs.getString("deviceHistory","[]"));}catch(Exception e){old=new org.json.JSONArray();}
        LinkedHashMap<String,org.json.JSONObject> records=new LinkedHashMap<>();
        for(RoomClient.Peer peer:list)if(peer.ready&&safe(peer.fingerprint).length()==64&&historySeenThisRoom.add(peer.fingerprint)){
            try{org.json.JSONObject o=new org.json.JSONObject();o.put("id",peer.fingerprint);o.put("name",peer.name);o.put("seen",System.currentTimeMillis());records.put(peer.fingerprint,o);}catch(Exception ignored){}
        }
        if(records.isEmpty())return;
        if(records.isEmpty())return;
        for(int i=0;i<old.length()&&records.size()<50;i++){org.json.JSONObject o=old.optJSONObject(i);if(o!=null&&!records.containsKey(o.optString("id")))records.put(o.optString("id"),o);}
        org.json.JSONArray out=new org.json.JSONArray();for(org.json.JSONObject o:records.values())if(out.length()<50)out.put(o);
        prefs.edit().putString("deviceHistory",out.toString()).apply();
    }
    private void showSettings() {
        if(nameInput!=null)saveName();
        LinearLayout fields=column();fields.setPadding(dp(20),dp(10),dp(20),dp(12));
        add(fields,muted("Device name"));EditText name=entry("Device name",displayName,InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_CAP_WORDS,32);add(fields,name);
        gap(fields,10);add(fields,heading("Appearance"));
        Spinner theme=new Spinner(this);theme.setContentDescription("App appearance");
        ArrayAdapter<String> choices=new ArrayAdapter<String>(this,android.R.layout.simple_spinner_item,TossTheme.NAMES){
            @Override public View getView(int position,View convertView,ViewGroup parent){
                TextView v=label(TossTheme.NAMES[position]+" ▾",15,text,true);v.setPadding(dp(12),dp(12),dp(16),dp(16));return v;
            }
            @Override public View getDropDownView(int position,View convertView,ViewGroup parent){
                TextView v=label(TossTheme.NAMES[position],15,text,true);v.setBackgroundColor(card);v.setPadding(dp(16),dp(15),dp(16),dp(15));return v;
            }
        };
        theme.setAdapter(choices);theme.setSelection(TossTheme.index(palette.id,dark));theme.setBackground(block(card,12,3));theme.setMinimumHeight(dp(52));add(fields,theme);
        gap(fields,10);add(fields,muted("Connection mode is available in the header. Changes apply to the next room."));
        gap(fields,10);add(fields,label("App updates",15,text,true));
        add(fields,action(availableUpdate==null?"Check for updates":"Update to "+availableUpdate.version,false,()->{
            if(availableUpdate==null){checkAppUpdates(false);}else offerAppUpdate();
        }));
        Switch audio=clipboardSwitch("Pop notification sound",enabledSound);add(fields,audio);
        add(fields,muted("Room and transfer notifications keep your active session running in the background. Android notification permission is needed to show progress."));
        add(fields,action("Manage Android notifications",false,()->{
            try{startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,getPackageName()));}
            catch(RuntimeException e){notifyUser("Open Android Settings > Apps > DropBridge > Notifications.");}
        }));
        gap(fields,10);add(fields,label("Trusted devices",15,text,true));
        Switch remember=clipboardSwitch("Offer to remember approved devices",rememberJoin);add(fields,remember);
        Switch transferAuto=clipboardSwitch("Open Transfers for incoming files",autoTransfers);add(fields,transferAuto);
        Switch fileAuto=clipboardSwitch("Auto accept file transfers",autoAcceptFiles);add(fields,fileAuto);
        Switch joinAuto=clipboardSwitch("Auto accept joining requests",autoAcceptJoins);add(fields,joinAuto);
        add(fields,muted("Automatic acceptance applies only to freshly verified remembered devices. Chat attachments need an initial approval; Always accept is scoped to the current conversation and connection."));
        gap(fields,10);add(fields,label("File sharing",15,text,true));
        Switch sendAuto=clipboardSwitch("Auto-send attached files",autoSendAttachments);add(fields,sendAuto);
        add(fields,muted("Offer new attachments immediately to the selected, connected recipients. Off by default. External Share files are offered automatically when you scan the receiver’s QR. Receiver approval rules still apply."));
        gap(fields,12);add(fields,label("Clipboard sharing",15,text,true));
        Switch clipOut=clipboardSwitch("Auto-send new copied text",clipboardSend);add(fields,clipOut);
        Switch clipIn=clipboardSwitch("Auto-copy incoming text",clipboardReceive);add(fields,clipIn);
        Switch words=clipboardSwitch("Include short single words",clipboardWords);add(fields,words);
        add(fields,muted("Android 10+ blocks reading clipboard outside the focused app, even when it runs in the background. Use Android's Share menu to send outside content. Clipboard settings are private-room only and require selected remembered devices. Likely secrets are skipped; no filter catches everything."));
        if(!inRoom){clipOut.setEnabled(false);clipIn.setEnabled(false);words.setEnabled(false);}
        ScrollView wrapper=new ScrollView(this);wrapper.addView(fields);
        showTossSheet("Settings",wrapper,"Apply",()->{
                palette=TossTheme.of(TossTheme.IDS[theme.getSelectedItemPosition()],dark);dark=palette.dark;enabledSound=audio.isChecked();rememberJoin=remember.isChecked();
                autoTransfers=transferAuto.isChecked();autoAcceptFiles=fileAuto.isChecked();autoAcceptJoins=joinAuto.isChecked();autoSendAttachments=sendAuto.isChecked();
                String title=trimName(name.getText().toString());displayName=title.isEmpty()?defaultDeviceName():title;client.setDeviceName(displayName);
                prefs.edit().putString("name",displayName).putBoolean("dark",dark).putString("theme",palette.id).putBoolean("sounds",enabledSound).putBoolean("rememberJoin",rememberJoin).putBoolean("autoAcceptFiles",autoAcceptFiles).putBoolean("autoTransfers",autoTransfers).putBoolean("autoAcceptJoins",autoAcceptJoins).putBoolean("autoSendAttachments",autoSendAttachments).apply();
                client.setAutoAcceptFiles(autoAcceptFiles);client.setAutoAcceptJoins(autoAcceptJoins);
                if(inRoom){
                    if(!clipOut.isChecked()){clipboardSend=false;clipboardSendScope.clear();}
                    else if(!clipboardSend){clipboardSendScope.clear();clipboardSend=captureClipboardScope(clipboardSendScope);if(!clipboardSend)notifyUser("Select verified remembered recipients in Send first.");}
                    if(!clipIn.isChecked()){clipboardReceive=false;clipboardReceiveScope.clear();}
                    else if(!clipboardReceive){clipboardReceiveScope.clear();clipboardReceive=captureClipboardScope(clipboardReceiveScope);if(!clipboardReceive)notifyUser("Select verified remembered recipients in Send first.");}
                    clipboardWords=words.isChecked();clipboardNote="";syncClipboardWatcher(true);
                }
                render();if(enabledSound)ping();
                updateRoomNotification();
            }, "About",this::showAbout);
    }

    private void showSaveLocation(){
        String tree=prefs.getString("saveTree","");
        String[] options={"Always ask","Custom folder"+(tree.isEmpty()?"":" · selected")};
        int selected=prefs.getBoolean("customSave",false)&&!tree.isEmpty()?1:0;
        dialog().setTitle("Save location").setSingleChoiceItems(options,selected,(d,which)->{
            d.dismiss();
            if(which==0){prefs.edit().putBoolean("customSave",false).apply();notifyUser("Always ask enabled.");}
            else folderPicker.launch(null);
        }).setNegativeButton("Cancel",null).show();
    }
    private Uri createInSaveTree(String name,String mime)throws Exception{
        String raw=prefs.getString("saveTree","");
        if(raw.isEmpty())throw new IllegalStateException("Choose a folder first");
        Uri tree=Uri.parse(raw);
        Uri parent=android.provider.DocumentsContract.buildDocumentUriUsingTree(tree,android.provider.DocumentsContract.getTreeDocumentId(tree));
        Uri result=android.provider.DocumentsContract.createDocument(getContentResolver(),parent,mime,safeFileName(name));
        if(result==null)throw new IllegalStateException("Folder unavailable");
        return result;
    }
    private void saveReceived(Uri source,String name){
        if(source==null)return;
        if(prefs.getBoolean("customSave",false)){
            try{
                String mime=getContentResolver().getType(source);
                Uri destination=createInSaveTree(name,mime==null?"application/octet-stream":mime);
                exportFile(source,destination);
            }catch(Exception e){notifyUser("Custom folder unavailable. Choose a new save location.");}
        }else{pendingSave=source;savePicker.launch(safeFileName(name));}
    }
    private void showFeatureGuide(){
        try(InputStream input=getAssets().open("guide-content.json")){
            java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();
            byte[] buffer=new byte[4096];int count;while((count=input.read(buffer))!=-1)bytes.write(buffer,0,count);
            org.json.JSONObject data=new org.json.JSONObject(bytes.toString("UTF-8"));
            String[] ids={"hinglish","en","hi","es","fr","ar"};
            String[] labels=new String[ids.length];for(int i=0;i<ids.length;i++)labels[i]=data.getJSONObject(ids[i]).getString("label");
            LinearLayout content=column();content.setPadding(dp(18),dp(8),dp(18),dp(12));
            add(content,muted("Language"));Spinner language=new Spinner(this);
            language.setBackground(block(card,12,3));language.setMinimumHeight(dp(48));language.setPadding(dp(12),dp(5),dp(12),dp(7));
            language.setAdapter(new ArrayAdapter<String>(this,android.R.layout.simple_spinner_dropdown_item,labels));add(content,language);
            LinearLayout topics=column();add(content,topics);
            Runnable renderGuide=()->{
                int index=language.getSelectedItemPosition();if(index<0)return;
                prefs.edit().putString("guideLanguage",ids[index]).apply();
                topics.removeAllViews();
                try{
                    org.json.JSONObject page=data.getJSONObject(ids[index]);gap(topics,8);add(topics,muted(page.getString("intro")));
                    org.json.JSONArray entries=page.getJSONArray("topics");
                    for(int j=0;j<entries.length();j++){
                        org.json.JSONArray pair=entries.getJSONArray(j);gap(topics,10);
                        add(topics,label(pair.getString(0),15,text,true));add(topics,label(pair.getString(1),13,text,false));
                    }
                    gap(topics,12);add(topics,muted("Credits to KKM with Chiku"));
                }catch(Exception ignored){}
            };
            String selected=prefs.getString("guideLanguage","hinglish");int index=java.util.Arrays.asList(ids).indexOf(selected);language.setSelection(Math.max(0,index));
            language.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener(){
                public void onItemSelected(android.widget.AdapterView<?> parent,View view,int position,long id){renderGuide.run();}
                public void onNothingSelected(android.widget.AdapterView<?> parent){}
            });renderGuide.run();
            ScrollView scroll=new ScrollView(this);scroll.addView(content);
            showTossSheet("DropBridge guide",scroll,"Close",null,null,null);
        }catch(Exception e){notifyUser("Guide unavailable.");}
    }
    private void showAbout() {
        LinearLayout content=column();content.setPadding(dp(18),dp(12),dp(18),dp(12));
        add(content,heading("DropBridge "+BuildConfig.VERSION_NAME));gap(content,6);
        add(content,muted("Open-source native Android file and text sharing. Encrypted private rooms. No account required."));
        add(content,muted("Credits to KKM with Chiku"));
        gap(content,10);String notices="";
        try(InputStream input=getAssets().open("licenses/THIRD-PARTY-NOTICES.txt");java.io.ByteArrayOutputStream b=new java.io.ByteArrayOutputStream()){
            byte[] buffer=new byte[4096];int n;while((n=input.read(buffer))!=-1)b.write(buffer,0,n);notices=b.toString("UTF-8");
        }catch(Exception ignored){notices="Poppins: copyright 2020 The Poppins Project Authors, licensed under the SIL Open Font License (OFL 1.1).";}
        add(content,label(notices,12,text,false));
        try {
            String[] names=getAssets().list("licenses");
            if(names!=null)for(String name:names)if(!name.equals("THIRD-PARTY-NOTICES.txt")){
                gap(content,7);add(content,action(name,false,()->showLicense("licenses/"+name,name)));
            }
        }catch(Exception ignored){}
        gap(content,7);add(content,action("Poppins font license",false,()->showLicense("fonts/OFL-Poppins.txt","Poppins license")));
        ScrollView view=new ScrollView(this);view.addView(content);
        dialog().setTitle("About and open source licenses").setView(view).setPositiveButton("Close",null).show();
    }
    private void showLicense(String path,String title) {
        try(InputStream in=getAssets().open(path);java.io.ByteArrayOutputStream b=new java.io.ByteArrayOutputStream()){
            byte[] buffer=new byte[4096];int n;while((n=in.read(buffer))!=-1)b.write(buffer,0,n);
            TextView content=label(b.toString("UTF-8"),12,text,false);content.setPadding(dp(18),dp(10),dp(18),dp(10));
            ScrollView scroll=new ScrollView(this);scroll.addView(content);
            dialog().setTitle(title).setView(scroll).setPositiveButton("Close",null).show();
        }catch(Exception e){notifyUser("License text unavailable.");}
    }
    private void renderDevices() {
        LinearLayout device=panel();add(device,heading(host?"Add a device":"Devices"));
        gap(device,8);requestBox=column();add(device,requestBox);fillRequests();
        if(host){
            inviteBox=column();gap(device,10);add(device,inviteBox);fillInvite();
        }
        gap(device,10);LinearLayout connectedHeader=row();
        weighted(connectedHeader,heading("Connected devices"));
        ImageView history=settingsIcon(this::showDeviceHistory,"Connection history");
        history.setImageResource(R.drawable.ic_history);connectedHeader.addView(history,lp(dp(46),dp(46)));
        add(device,connectedHeader);gap(device,7);
        peerBox=column();add(device,peerBox);fillPeers();
        add(body,device);gap(body,12);
        LinearLayout trusted=panel();
        add(trusted,action("Remembered devices "+(rememberedExpanded?"↑":"↓"),false,()->{rememberedExpanded=!rememberedExpanded;render();}));
        trustBox=column();
        if(rememberedExpanded){gap(trusted,6);add(trusted,muted("Forgetting revokes future automatic acceptance."));gap(trusted,8);add(trusted,trustBox);fillRemembered(trustBox,false);}
        add(body,trusted);
    }
    private void fillInvite() {
        if(inviteBox==null)return;inviteBox.removeAllViews();codeBox=null;
        if(offlineHosting){
            Switch visible=clipboardSwitch("Visible on this private network",nearbyVisible);
            visible.setOnCheckedChangeListener((b,on)->{nearbyVisible=on;if(on&&!nearby.setNearbyVisible(foreground)){nearbyVisible=false;b.setChecked(false);notifyUser("Could not make this room visible.");}else if(!on)nearby.setNearbyVisible(false);});add(inviteBox,visible);
        }
        add(inviteBox,action(qrExpanded?"Hide invitation QR ↑":"Show invitation QR ↓",false,()->{qrExpanded=!qrExpanded;fillInvite();}));
        if(!qrExpanded)return;gap(inviteBox,8);
        if(offlineHosting&&!hotspotSsid.isEmpty()){
            add(inviteBox,muted("First connect the other device to this hotspot:"));
            add(inviteBox,label(hotspotSsid,15,text,true));
            add(inviteBox,label("Password: "+hotspotPassword,13,text,false));
            add(inviteBox,action("Copy hotspot password",false,()->copyText(hotspotPassword,"Hotspot password")));
            gap(inviteBox,6);add(inviteBox,action("Show hotspot Wi-Fi QR",false,this::showWifiQr));
            gap(inviteBox,10);
        }
        String invitation=activeInvite.isEmpty()?safe(client.invite()):activeInvite;
        if(invitation.isEmpty()){add(inviteBox,muted("Invitation is being prepared…"));return;}
        ImageView qr=new ImageView(this);qr.setContentDescription("DropBridge private invitation QR");
        try {
            if(!invitation.equals(qrValue)||qrBitmap==null){qrBitmap=makeQr(invitation);qrValue=invitation;}
            qr.setImageBitmap(qrBitmap);qr.setOnClickListener(v->{qrExpanded=false;fillInvite();});qr.setClickable(true);
            LinearLayout.LayoutParams size=lp(dp(188),dp(188));size.gravity=Gravity.CENTER_HORIZONTAL;
            qr.setBackground(shape(Color.WHITE,12,line));qr.setPadding(dp(9),dp(9),dp(9),dp(9));inviteBox.addView(qr,size);
        }catch(Exception e){add(inviteBox,muted("QR unavailable. Use the complete invitation link."));}
        gap(inviteBox,9);TextView help=muted("Scan inside DropBridge on the other device, or share the invite. On Windows use the same private Wi-Fi for offline LAN.");help.setGravity(Gravity.CENTER);add(inviteBox,help);gap(inviteBox,10);
        add(inviteBox,action("Copy invite link",true,()->copyText(invitation,"Room invitation")));
        if(ONLINE.equals(base)||invitation.startsWith(ONLINE)){gap(inviteBox,7);add(inviteBox,action("Share invite",false,()->{
            Intent send=new Intent(Intent.ACTION_SEND);send.setType("text/plain");send.putExtra(Intent.EXTRA_TEXT,invitation);
            startActivity(Intent.createChooser(send,"Share private invitation"));
        }));}
        gap(inviteBox,7);add(inviteBox,action("New room code and PIN",false,()->client.requestShortCode()));
        codeBox=column();add(inviteBox,codeBox);fillCodes();
    }
    private Bitmap makeQr(String value)throws Exception {
        BitMatrix matrix=new QRCodeWriter().encode(value,BarcodeFormat.QR_CODE,320,320);
        int w=matrix.getWidth(),h=matrix.getHeight();int[] pixels=new int[w*h];
        for(int y=0;y<h;y++)for(int x=0;x<w;x++)pixels[y*w+x]=matrix.get(x,y)?Color.BLACK:Color.WHITE;
        Bitmap bitmap=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);bitmap.setPixels(pixels,0,w,0,0,w,h);return bitmap;
    }
    private void fillCodes() {
        if(codeBox==null)return;codeBox.removeAllViews();
        if(!roomCode.isEmpty()){
            gap(codeBox,8);LinearLayout numbers=row();
            LinearLayout c=column(),p=column();c.setPadding(dp(8),dp(8),dp(8),dp(8));p.setPadding(dp(8),dp(8),dp(8),dp(8));
            c.setBackground(shape(incoming,9,line));p.setBackground(shape(incoming,9,line));
            add(c,muted("ROOM CODE"));roomCodeText=label(roomCode,21,accent,true);add(c,roomCodeText);
            add(p,muted("PRIVATE PIN"));roomPinText=label(roomPin,21,accent,true);add(p,roomPinText);
            weighted(numbers,c);space(numbers,8);weighted(numbers,p);add(codeBox,numbers);
            add(codeBox,muted("One-use code. Compare the verification number on both devices."));
            
        }
        if(!trustedPin.isEmpty()){
            gap(codeBox,8);add(codeBox,muted("PIN for remembered devices"));
            trustedPinText=label(trustedPin,22,accent,true);add(codeBox,trustedPinText);
            add(codeBox,muted("Room-scoped PIN. Only devices already remembered by this host can join with it."));
            gap(codeBox,5);add(codeBox,action("New trusted PIN",false,()->client.rotateTrustedPin()));
        }
    }
    private void fillRequests() {
        if(requestBox==null)return;requestBox.removeAllViews();
        if(requests.isEmpty())return;
        add(requestBox,heading("Connection requests"));gap(requestBox,8);
        for(RoomClient.JoinRequest request:requests){
            LinearLayout item=column();item.setPadding(dp(12),dp(12),dp(12),dp(12));item.setBackground(shape(incoming,12,line));
            add(item,label(request.name+" wants to connect",15,text,true));
            String sas=safe(request.sas);
            if(!sas.isEmpty()){add(item,muted("Check this number on the other device before approving."));add(item,label(sas,26,accent,true));}
            add(item,muted(request.remembered?"Verified remembered device":request.verified?"Verified device identity":request.identityOffered?"Verifying device identity…":"No persistent identity offered · one-time approval only"));
            if(request.automatic){
                add(item,muted("Remembered connection: checking secure proof. No repeated approval needed."));
                add(item,destructive("Decline",()->client.deny(request.id)));
            }else{
                CheckBox remember=check("Remember this verified device",
                        request.identityOffered&&requestRemember.getOrDefault(request.id,true));
                remember.setEnabled(request.identityOffered&&!request.remembered);add(item,remember);
                if(request.identityOffered&&!request.verified)add(item,muted("Wait for verification, or uncheck Remember to approve just this connection."));
                Button approve=action("Approve",true,()->client.approve(request.id,remember.isChecked()));
                buttonEnabled(approve,(!remember.isChecked()||request.verified));
                remember.setOnCheckedChangeListener((view,on)->{requestRemember.put(request.id,on);buttonEnabled(approve,!on||request.verified);});
                LinearLayout actions=row();weighted(actions,approve);
                space(actions,7);weighted(actions,destructive("Decline",()->client.deny(request.id)));add(item,actions);
            }
            add(requestBox,item);gap(requestBox,7);
        }
    }
    private void fillPeers() {
        if(peerBox==null)return;peerBox.removeAllViews();
        add(peerBox,muted(displayName+(host?" · You, host":" · You")));
        for(RoomClient.Peer peer:peers){
            LinearLayout item=column();item.setPadding(dp(11),dp(9),dp(11),dp(9));item.setBackground(shape(incoming,11,0));
            add(item,label(peer.name,14,text,true));
            boolean rememberedPeer=isRemembered(peer);
            String desc=peer.ready?((rememberedPeer?"Remembered · ":peer.trusted?"Auto-accept on (this room) · ":"Verified · ")+(peer.trusted&&autoAcceptFiles?"Auto-accept files":"File approval required")+" · "+client.route(peer)):"Authenticating / reconnecting…";
            add(item,muted(desc));
            if(peer.ready){
                LinearLayout actions=row();
                if(!rememberedPeer&&!safe(peer.fingerprint).isEmpty())weighted(actions,action("Remember & auto-accept",false,()->confirmRemember(peer)));
                if(rememberedPeer&&!safe(peer.fingerprint).isEmpty())weighted(actions,destructive("Forget",()->confirmForget(peer.fingerprint,peer.name)));
                if(peer.trusted&&autoAcceptFiles){if(actions.getChildCount()>0){gap(item,5);add(item,actions);actions=row();}weighted(actions,action("Pause auto-accept",false,()->client.revokeAutoAccept(peer.id)));}
                else if(rememberedPeer&&autoAcceptFiles){if(actions.getChildCount()>0){gap(item,5);add(item,actions);actions=row();}weighted(actions,action("Resume auto-accept",false,()->confirmRemember(peer)));}
                if(host){if(actions.getChildCount()>0)space(actions,6);weighted(actions,destructive("Remove",()->client.kick(peer.id)));}
                if(actions.getChildCount()>0){gap(item,6);add(item,actions);}
            }
            gap(peerBox,7);add(peerBox,item);
        }
        if(peers.isEmpty())add(peerBox,muted("No other devices connected yet."));
    }
    private boolean isRemembered(RoomClient.Peer peer) {
        if(safe(peer.fingerprint).isEmpty())return false;
        for(RoomClient.Remembered known:remembered)if(peer.fingerprint.equals(known.id))return true;
        return false;
    }
    private void confirmRemember(RoomClient.Peer peer) {
        dialog().setTitle("Remember "+peer.name+"?")
                .setMessage("Verified identity will be saved. This device may send files without a new confirmation when trusted. Files are never opened automatically.")
                .setPositiveButton("Remember",(d,w)->client.rememberPeer(peer.id)).setNegativeButton("Cancel",null).show();
    }
    private void confirmForget(String id,String name) {
        dialog().setTitle("Forget "+name+"?")
                .setMessage("Future automatic file acceptance and trusted pairing with this device will be revoked.")
                .setPositiveButton("Forget",(d,w)->client.forgetDevice(id)).setNegativeButton("Cancel",null).show();
    }
    private void fillRemembered(LinearLayout list,boolean home) {
        if(list==null)return;list.removeAllViews();
        if(remembered.isEmpty()&&client!=null) {
            try { List<RoomClient.Remembered> all=client.remembered();if(all!=null)remembered.addAll(all); }catch(RuntimeException ignored){}
        }
        if(remembered.isEmpty()){add(list,muted("No remembered devices yet."));return;}
        LinkedHashMap<String,RoomClient.Remembered> unique=new LinkedHashMap<>();
        for(RoomClient.Remembered d:remembered){
            RoomClient.Remembered old=unique.get(d.id);
            if(old==null||(d.host&&!safe(d.handle).isEmpty()&&(!old.host||safe(old.handle).isEmpty())))unique.put(d.id,d);
        }
        for(RoomClient.Remembered device:unique.values()) {
            LinearLayout item=column();item.setPadding(dp(11),dp(9),dp(11),dp(9));item.setBackground(shape(incoming,11,0));
            add(item,label(device.name,14,text,true));add(item,muted((device.host?"Remembered host":"Remembered device")+" · "+device.id.substring(0,Math.min(12,device.id.length()))));
            LinearLayout actions=row();
            if(home&&device.host&&!safe(device.handle).isEmpty()){
                weighted(actions,action("Join with PIN",true,()->trustedJoinDialog(device)));space(actions,6);
            }else if(home&&device.host){
                add(item,muted("Join with a fresh invitation."));
            }
            weighted(actions,destructive("Forget",()->confirmForget(device.id,device.name)));
            add(item,actions);add(list,item);gap(list,7);
        }
    }
    private void trustedJoinDialog(RoomClient.Remembered device) {
        if(busy()||inRoom)return;
        LinearLayout fields=column();fields.setPadding(dp(20),dp(8),dp(20),dp(10));
        add(fields,muted("Enter the current PIN displayed by "+device.name+". The device identity will be verified."));
        EditText pin=entry("4-digit PIN","",InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD,4);add(fields,pin);
        AlertDialog dialog=dialog().setTitle("Connect to "+device.name).setView(fields).setPositiveButton("Connect",null).setNegativeButton("Cancel",null).create();
        dialog.setOnShowListener(v->dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(w->{
            String value=pin.getText().toString().trim();
            if(!PIN.matcher(value).matches()){pin.setError("Enter 4 digits");return;}
            saveName();awaitExternalHost=!externalFiles.isEmpty();dialog.dismiss();openingRoom=true;status="Connecting";detail="";render();session.prepareRoom();client.joinTrusted(device,value,displayName);
        }));dialog.show();
    }

    private void renderSend() {
        boolean clipMode="Clipboard".equals(mode);
        LinearLayout panel=panel();add(panel,heading(clipMode?"Clipboard":"Send"));gap(panel,10);
        recipientBox=column();recipientBox.setBackground(shape(card,12,line));recipientBox.setPadding(dp(10),dp(6),dp(10),dp(6));
        add(panel,recipientBox);fillRecipients();gap(panel,10);
        composer=entry("Type or paste text or a link…",shareDraft,InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE,MAX_TEXT);
        composer.setGravity(Gravity.TOP|Gravity.START);composer.setMinHeight(dp(112));composer.setMaxLines(8);composer.setContentDescription("Text to send");
        watch(composer,v->{shareDraft=v;updateActions();});add(panel,composer);gap(panel,9);
        LinearLayout actions=row();
        weighted(actions,action("Paste",false,this::pasteClipboard));space(actions,7);
        sendTextButton=action("Send ↑",true,()->sendText(false));weighted(actions,sendTextButton);add(panel,actions);
        if(!clipMode){
            gap(panel,8);LinearLayout attachments=row();
            weighted(attachments,action("Attach files",false,this::openFilePicker));space(attachments,7);
            weighted(attachments,action("Photos / videos",false,()->openAttachmentPicker(false,true)));add(panel,attachments);
            filesBox=column();add(panel,filesBox);fillFiles();
            sendFilesButton=action("Send selected files",true,this::sendFiles);add(panel,sendFilesButton);sendFilesButton.setVisibility(files.isEmpty()?View.GONE:View.VISIBLE);
        }else{
            gap(panel,9);sendClipboardButton=action("Send as clipboard",true,()->sendText(true));add(panel,sendClipboardButton);
        }
        add(body,panel);gap(body,10);
        LinearLayout controls=panel();
        LinearLayout line0=row();TextView title=label("Clipboard sync",15,text,true);line0.addView(title,new LinearLayout.LayoutParams(0,WRAP,1));
        line0.addView(settingsIcon(this::showSettings,"Clipboard settings"),lp(dp(44),dp(44)));add(controls,line0);gap(controls,4);
        clipboardStateView=muted("");add(controls,clipboardStateView);refreshClipboardNote();
        if(clipboardSend||clipboardReceive){gap(controls,6);add(controls,action("Pause sync",false,()->{clipboardSend=clipboardReceive=clipboardWords=false;clipboardNote="";clipboardSendScope.clear();clipboardReceiveScope.clear();stopClipboardWatcher();render();}));}
        if(clipMode){gap(controls,5);add(controls,muted("Share selected text from another app using Android's Share menu. Automatic clipboard reading is foreground only."));}
        add(body,controls);
    }
    private Switch clipboardSwitch(String title,boolean checked){
        Switch toggle=new Switch(this);toggle.setText(title);toggle.setTextColor(text);toggle.setTypeface(regular);toggle.setTextSize(13);toggle.setMinHeight(dp(48));toggle.setChecked(checked);
        toggle.setThumbTintList(android.content.res.ColorStateList.valueOf(Color.WHITE));
        android.content.res.ColorStateList states=new android.content.res.ColorStateList(new int[][]{new int[]{android.R.attr.state_checked},new int[]{}},new int[]{palette.c,line});
        toggle.setTrackTintList(states);return toggle;
    }
    private boolean roomClipboardAllowed(){return inRoom&&onlineState()&&foreground&&hasWindowFocus()&&clipboardManager!=null;}
    private boolean captureClipboardScope(Map<String,String> scope){
        for(RoomClient.Peer peer:readyPeers())
            if(peer.trusted&&isRemembered(peer)&&selected.contains(peer.id))
                scope.put(peer.id,peer.fingerprint);
        return !scope.isEmpty();
    }
    private ArrayList<String> trustedRecipients(Map<String,String> granted){
        ArrayList<String> result=new ArrayList<>();
        for(RoomClient.Peer peer:readyPeers())
            if(peer.trusted&&isRemembered(peer)&&selected.contains(peer.id)&&peer.fingerprint.equals(granted.get(peer.id)))result.add(peer.id);
        return result;
    }
    private void refreshClipboardNote(){
        if(clipboardStateView==null)return;
        if(!clipboardSend&&!clipboardReceive){clipboardStateView.setText("Paused · no clipboard monitoring");return;}
        if(!roomClipboardAllowed()){clipboardStateView.setText("Paused while the app is not focused");return;}
        if((!clipboardSend||trustedRecipients(clipboardSendScope).isEmpty())&&(!clipboardReceive||trustedRecipients(clipboardReceiveScope).isEmpty())){clipboardStateView.setText("Select originally approved remembered devices, or re-enable to change recipients");return;}
        clipboardStateView.setText(clipboardNote.isEmpty()?"Enabled · foreground only":clipboardNote);
    }
    private void stopClipboardWatcher(){
        if(clipboardWatching&&clipboardManager!=null){try{clipboardManager.removePrimaryClipChangedListener(clipboardListener);}catch(RuntimeException ignored){}}
        clipboardWatching=false;clipboardDigest="";clipboardTargets.clear();
    }
    private String readClipboard(){
        if(!roomClipboardAllowed())return "";
        try{
            ClipData clip=clipboardManager.getPrimaryClip();
            CharSequence value=clip==null||clip.getItemCount()==0?null:clip.getItemAt(0).getText();
            return value==null?"":value.toString();
        }catch(RuntimeException e){return "";}
    }
    private static String sha(String value){
        try{
            byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return android.util.Base64.encodeToString(digest,android.util.Base64.NO_WRAP);
        }catch(Exception e){return "";}
    }
    private void syncClipboardWatcher(boolean baseline){
        if(clipboardManager==null)return;
        if(!clipboardSend||!roomClipboardAllowed()||trustedRecipients(clipboardSendScope).isEmpty()){stopClipboardWatcher();refreshClipboardNote();return;}
        Set<String> current=new LinkedHashSet<>(trustedRecipients(clipboardSendScope));
        if(!clipboardWatching||baseline||!current.equals(clipboardTargets))clipboardDigest=sha(readClipboard());
        clipboardTargets.clear();clipboardTargets.addAll(current);
        if(!clipboardWatching){try{clipboardManager.addPrimaryClipChangedListener(clipboardListener);clipboardWatching=true;}catch(RuntimeException ignored){}}
        refreshClipboardNote();
    }
    private void onClipboardChanged(){
        if(!clipboardWatching||!clipboardSend||!roomClipboardAllowed())return;
        ArrayList<String> ids=trustedRecipients(clipboardSendScope);if(ids.isEmpty())return;
        String value=readClipboard(),hash=sha(value);
        if(hash.isEmpty()||hash.equals(clipboardDigest))return;
        clipboardDigest=hash;
        if(!ClipboardPolicy.safe(value,clipboardWords)){clipboardNote="Skipped possible sensitive clipboard text";refreshClipboardNote();return;}
        client.sendText(ids,value,true);clipboardNote="Clipboard shared to selected trusted devices";refreshClipboardNote();
    }
    @Override public void onClipboardText(String peerId,String value){
        if(!clipboardReceive||!roomClipboardAllowed()||!trustedRecipients(clipboardReceiveScope).contains(peerId))return;
        if(!ClipboardPolicy.safe(value,clipboardWords)){clipboardNote="Incoming clipboard text kept in Inbox (filter)";refreshClipboardNote();return;}
        try{clipboardDigest=sha(value);clipboardManager.setPrimaryClip(ClipData.newPlainText("DropBridge received clipboard",value));clipboardNote="Incoming text copied while focused";refreshClipboardNote();}
        catch(RuntimeException e){clipboardNote="Clipboard unavailable · tap Copy in Inbox";refreshClipboardNote();}
    }
    private void fillRecipients() {
        if(recipientBox==null)return;recipientBox.removeAllViews();
        LinearLayout title=row();TextView lab=label("Recipients",13,text,true);title.addView(lab,new LinearLayout.LayoutParams(0,WRAP,1));
        Button all=action("Select all",false,()->{selected.clear();for(RoomClient.Peer p:readyPeers())selected.add(p.id);recipientTouched=true;fillRecipients();updateActions();syncClipboardWatcher(true);});
        Button none=action("Clear",false,()->{selected.clear();recipientTouched=true;fillRecipients();updateActions();syncClipboardWatcher(true);});
        all.setTextSize(11);none.setTextSize(11);all.setMinHeight(dp(37));none.setMinHeight(dp(37));title.addView(all);space(title,4);title.addView(none);add(recipientBox,title);
        List<RoomClient.Peer> ready=readyPeers();
        if(ready.isEmpty()){add(recipientBox,muted("Invite or reconnect a device to send."));return;}
        for(RoomClient.Peer peer:ready){
            CheckBox cb=check(peer.name+(isRemembered(peer)?"  ·  Remembered":""),selected.contains(peer.id));
            cb.setOnCheckedChangeListener((button,on)->{recipientTouched=true;if(on)selected.add(peer.id);else selected.remove(peer.id);updateActions();syncClipboardWatcher(true);});
            add(recipientBox,cb);
        }
    }
    private ArrayList<String> recipients() {
        ArrayList<String> ids=new ArrayList<>();
        for(RoomClient.Peer peer:readyPeers())if(selected.contains(peer.id))ids.add(peer.id);return ids;
    }
    private void updateActions() {
        boolean connected=!recipients().isEmpty();
        buttonEnabled(sendTextButton,connected&&!shareDraft.trim().isEmpty());
        buttonEnabled(sendClipboardButton,connected&&!shareDraft.trim().isEmpty());
        buttonEnabled(sendFilesButton,connected&&!files.isEmpty());
        buttonEnabled(chatSendButton,!chatRecipients().isEmpty()&&!chatDraft.trim().isEmpty());
    }
    private String recipientsLabel(Collection<String> target){
        ArrayList<String> names=new ArrayList<>();for(RoomClient.Peer p:readyPeers())if(target.contains(p.id))names.add(p.name);return android.text.TextUtils.join(", ",names);
    }
    private void sendText(boolean clipboard) {
        ArrayList<String> target=recipients();String message=shareDraft;
        if(target.isEmpty()){notifyUser("Select a connected device first.");return;}
        if(message.trim().isEmpty()){notifyUser("Enter text or paste from the clipboard.");return;}
        if(message.length()>MAX_TEXT){notifyUser("Text is too long (maximum "+MAX_TEXT+" characters).");return;}
        Runnable confirm=()->{
            if(!target.equals(recipients())||!message.equals(shareDraft)){notifyUser("Selection changed. Review the recipients again.");return;}
            client.sendText(target,message,clipboard);externalTextReview=false;
            shareDraft="";if(composer!=null)composer.setText("");hideKeyboard();updateActions();
        };
        if(externalTextReview)dialog().setTitle("Send shared text?").setMessage("Send the reviewed text to "+recipientsLabel(target)+"?")
            .setPositiveButton("Send",(d,w)->confirm.run()).setNegativeButton("Cancel",null).show();
        else confirm.run();
    }
    private void pasteClipboard() {
        if(!foreground){notifyUser("Open DropBridge to use the clipboard.");return;}
        try {
            ClipboardManager clipboard=(ClipboardManager)getSystemService(CLIPBOARD_SERVICE);
            ClipData clip=clipboard.getPrimaryClip();
            if(clip==null||clip.getItemCount()==0||clip.getItemAt(0).getText()==null){notifyUser("No plain text copied.");return;}
            String value=clip.getItemAt(0).getText().toString();
            if(value.length()>MAX_TEXT){notifyUser("Clipboard text is too long. Copy a shorter selection.");return;}
            shareDraft=value;if(composer!=null)composer.setText(value);updateActions();
        }catch(RuntimeException e){notifyUser("Clipboard is unavailable. Paste manually.");}
    }
    private void copyText(String value,String title) {
        if(!foreground){notifyUser("Open DropBridge first.");return;}
        try {
            ClipboardManager manager=(ClipboardManager)getSystemService(CLIPBOARD_SERVICE);
            if(clipboardWatching)clipboardDigest=sha(value);manager.setPrimaryClip(ClipData.newPlainText(title,value));notifyUser("Copied");
        }catch(RuntimeException e){notifyUser("Clipboard unavailable.");}
    }
    private void keepReadPermission(Uri uri){
        if(uri==null)return;
        try{getContentResolver().takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION);}catch(RuntimeException ignored){}
    }
    private void openFilePicker(){openAttachmentPicker(false,false);}
    private void openChatFilePicker(){
        dialog().setTitle("Attach to chat").setItems(new String[]{"Files","Photos / videos"},(d,which)->openAttachmentPicker(true,which==1)).setNegativeButton("Cancel",null).show();
    }
    private void openAttachmentPicker(boolean chat,boolean media){
        if(!inRoom)return;
        if(chat){
            chatPickerTargets=new ArrayList<>(chatRecipients());chatPickerScope=chatConversation;
            if(chatPickerTargets.isEmpty()){notifyUser("Choose a connected device first.");return;}
            chatPickerAutoArmed=autoSendAttachments&&AutomaticSendPolicy.mayAutoSend(chatPickerTargets,readyPeers().size(),chatConversationTouched);
        }else{
            pickerTargets=new ArrayList<>(recipients());
            pickerAutoArmed=autoSendAttachments&&AutomaticSendPolicy.mayAutoSend(pickerTargets,readyPeers().size(),recipientTouched);
        }
        try{
            if(media){
                PickVisualMediaRequest request=new PickVisualMediaRequest.Builder().setMediaType(ActivityResultContracts.PickVisualMedia.ImageAndVideo.INSTANCE).build();
                (chat?chatMediaPicker:mediaPicker).launch(request);
            }else (chat?chatFilePicker:filePicker).launch(new String[]{"*/*"});
        }catch(android.content.ActivityNotFoundException e){
            // Rare devices without a media picker still have the regular document picker.
            if(media)try{(chat?chatFilePicker:filePicker).launch(new String[]{"image/*","video/*"});return;}
                catch(android.content.ActivityNotFoundException ignored){}
            if(chat)chatPickerAutoArmed=false;else pickerAutoArmed=false;
            notifyUser("No file picker is available on this device.");
        }
    }
    private boolean queueFile(Uri uri) {
        if(uri==null||files.contains(uri))return false;
        if(files.size()>=MAX_FILES){notifyUser("Up to "+MAX_FILES+" files at a time.");return false;}
        files.add(uri);return true;
    }
    private boolean hasReadyPeer(String id){for(RoomClient.Peer peer:readyPeers())if(peer.id.equals(id))return true;return false;}
    private boolean supportsDirectShare(String id){for(RoomClient.Peer peer:readyPeers())if(peer.id.equals(id))return peer.directShareCapable;return false;}
    private boolean allSupportDirectShare(Collection<String> ids){for(String id:ids)if(!supportsDirectShare(id))return false;return !ids.isEmpty();}
    private void dispatchFiles(Collection<String> targets,Collection<Uri> chosen,boolean chat,boolean all){
        dispatchFiles(targets,chosen,chat,all,false);
    }
    private void dispatchFiles(Collection<String> targets,Collection<Uri> chosen,boolean chat,boolean all,boolean ordinaryExternal){
        // RoomClient revalidates the exact authenticated peer IDs and room generation before sending.
        if(targets.isEmpty()||chosen.isEmpty())return;
        if(!chat&&!ordinaryExternal&&!java.util.Collections.disjoint(externalFiles,chosen)&&!allSupportDirectShare(targets)){
            notifyUser("Receiver needs an update for direct Share. Review the queued files and send normally if you choose.");return;
        }
        if(chat){for(Uri uri:chosen)client.sendChatFile(targets,uri,all);}
        else{
            for(Uri uri:chosen){
                if(externalFiles.contains(uri)&&!ordinaryExternal)client.sendDirectShareFile(targets,uri);
                else client.sendFile(targets,uri);
            }
            files.removeAll(chosen);externalFiles.removeAll(chosen);externalFileReview=!externalFiles.isEmpty();
            if(inRoom){switchTab(2);notifyUser("File offer sent");}
        }
    }
    private void offerExternalTo(String id){
        if(!hasReadyPeer(id)||externalFiles.isEmpty())return;
        if(!supportsDirectShare(id)){
            // A valid pair can become ready just before its authenticated capability arrives.
            if(id.equals(pendingExternalPeer))return;
            pendingExternalPeer=id;final long attempt=++externalPeerGeneration;
            ui.postDelayed(()->{
                if(attempt!=externalPeerGeneration||!id.equals(pendingExternalPeer))return;
                if(supportsDirectShare(id)){offerExternalTo(id);return;}
                pendingExternalPeer="";awaitExternalHost=false;
                if(!inRoom||externalFiles.isEmpty())return;
                if(hasReadyPeer(id)){selected.clear();selected.add(id);recipientTouched=true;}
                showQueuedFiles();
                notifyUser("Receiver needs a DropBridge update for direct Share. Tap Send to review an ordinary offer instead.");
            },5000);
            return;
        }
        awaitExternalHost=false;pendingExternalPeer="";externalPeerGeneration++;directSharePeer=id;
        selected.clear();selected.add(id);recipientTouched=true;
        ArrayList<Uri> chosen=new ArrayList<>(externalFiles);chosen.retainAll(files);
        dispatchFiles(java.util.Collections.singletonList(id),chosen,false,false);
    }
    private void chooseExternalRecipient(){
        if(!inRoom||externalFiles.isEmpty())return;
        ArrayList<String> names=new ArrayList<>(),ids=new ArrayList<>();
        for(RoomClient.Peer peer:readyPeers()){names.add(peer.name);ids.add(peer.id);}
        if(ids.isEmpty()){notifyUser("Waiting for a connected device. Select a recipient and tap Send.");return;}
        dialog().setTitle("Share files with…").setItems(names.toArray(new String[0]),(d,index)->{
            if(hasReadyPeer(ids.get(index)))offerExternalTo(ids.get(index));else notifyUser("Device disconnected. Choose the recipient again.");
        }).setNegativeButton("Later",null).show();
    }
    private void maybeOfferPairedShare(){
        if(!pendingExternalPeer.isEmpty()&&supportsDirectShare(pendingExternalPeer)){offerExternalTo(pendingExternalPeer);return;}
        if(!awaitExternalHost||!inRoom||host||externalFiles.isEmpty())return;
        for(RoomClient.Peer peer:readyPeers())if(peer.host){offerExternalTo(peer.id);return;}
    }
    private void showQueuedFiles() {
        if(inRoom&&tab==1&&!chatOpen&&"Normal".equals(mode)){fillFiles();updateActions();}
        else if(inRoom){setModeInternal("Normal");tab=1;chatOpen=false;render();}
        else render();
    }
    private String fileName(Uri uri) {
        try(Cursor cursor=getContentResolver().query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){
            if(cursor!=null&&cursor.moveToFirst()){
                String name=cursor.getString(0);if(name!=null&&!name.trim().isEmpty())return name;
            }
        }catch(RuntimeException ignored){}
        String last=uri.getLastPathSegment();return last==null?"File":last;
    }
    private void fillFiles() {
        if(filesBox==null)return;filesBox.removeAllViews();
        for(Uri uri:files){
            LinearLayout item=row();item.setPadding(dp(10),dp(7),dp(7),dp(7));item.setBackground(shape(incoming,11,0));
            TextView title=label(fileName(uri),13,text,false);
            item.addView(title,new LinearLayout.LayoutParams(0,WRAP,1));
            item.addView(destructive("×",()->{files.remove(uri);externalFiles.remove(uri);externalFileReview=!externalFiles.isEmpty();fillFiles();updateActions();}));
            gap(filesBox,7);add(filesBox,item);
        }
        if(!files.isEmpty())gap(filesBox,7);
        if(sendFilesButton!=null)sendFilesButton.setVisibility(files.isEmpty()?View.GONE:View.VISIBLE);
    }
    private void sendFiles() {
        ArrayList<String> target=recipients();
        if(target.isEmpty()||files.isEmpty()){notifyUser("Choose files and connected recipients.");return;}
        List<Uri> copy=new ArrayList<>(files);
        boolean legacyExternal=!java.util.Collections.disjoint(externalFiles,copy)&&!allSupportDirectShare(target);
        Runnable confirm=()->{
            if(!AutomaticSendPolicy.sameTargets(target,recipients())||!copy.equals(files)){notifyUser("Selection changed. Review the files and recipients again.");return;}
            awaitExternalHost=false;pendingExternalPeer="";externalPeerGeneration++;
            dispatchFiles(target,copy,false,false,legacyExternal);
        };
        if(legacyExternal)dialog().setTitle("Receiver update needed for direct Share").setMessage("Offer these files to "+recipientsLabel(target)+" as ordinary transfers? Older DropBridge versions may automatically accept ordinary files from remembered devices.")
            .setPositiveButton("Offer normally",(d,w)->confirm.run()).setNegativeButton("Cancel",null).show();
        else if(externalFileReview)dialog().setTitle("Send "+copy.size()+" shared file(s)?").setMessage("Offer these files to "+recipientsLabel(target)+"?")
            .setPositiveButton("Send",(d,w)->confirm.run()).setNegativeButton("Cancel",null).show();
        else confirm.run();
    }

    private void renderTransfers() {
        LinearLayout panel=panel();LinearLayout title=row();TextView heading=heading("Transfers");title.addView(heading,new LinearLayout.LayoutParams(0,WRAP,1));
        title.addView(action("Clear finished",false,()->{
            // Never clear an unexported received file merely to tidy the inbox.
            transfers.entrySet().removeIf(e->e.getValue().complete&&!e.getValue().chatFile&&(!e.getValue().file||!e.getValue().incoming));
            fillTransfers();
        }));add(panel,title);gap(panel,10);
        add(panel,action("Save location",false,this::showSaveLocation));gap(panel,8);
        transferBox=column();add(panel,transferBox);fillTransfers();add(body,panel);
    }
    private void queueTransferRender() {
        if(transferBox==null||transferRenderPending)return;transferRenderPending=true;
        ui.postDelayed(()->{transferRenderPending=false;fillTransfers();},350);
    }
    private void fillTransfers() {
        if(transferBox==null)return;
        transferBox.removeAllViews();
        addBulkDownload(transferBox,new ArrayList<>(transfers.values()));
        if(transfers.isEmpty()){add(transferBox,muted("Nothing shared yet. Incoming files appear here."));return;}
        ArrayList<RoomClient.Transfer> list=new ArrayList<>(transfers.values());
        int width=Math.max(dp(200),contentWidth()-dp(76));
        for(int i=list.size()-1;i>=0;i--){
            RoomClient.Transfer tr=list.get(i);if(tr.chat)continue;
            LinearLayout item=column();item.setPadding(dp(13),dp(13),dp(13),dp(12));int surface=!tr.incoming?outgoing:tr.canAccept?palette.d:incoming;
            item.setBackground(block(surface,14,4));item.setPadding(dp(13),dp(13),dp(17),dp(16));int ink=surface==incoming?text:palette.ink;int quiet=surface==incoming?muted:0xff27313a;
            LinearLayout.LayoutParams itemSize=lp((int)(width*.88f),WRAP);itemSize.gravity=tr.incoming?Gravity.START:Gravity.END;itemSize.bottomMargin=dp(10);
            String title=(tr.incoming?"From ":"To ")+safe(tr.peerName);
            add(item,label(title,15,ink,true));
            if(tr.file){gap(item,4);add(item,label(safe(tr.name),13,ink,false));add(item,label(bytes(tr.size),12,quiet,false));}
            else{add(item,label(tr.clipboard?"Clipboard message":"Encrypted message",12,quiet,false));if(tr.incoming&&!safe(tr.text).isEmpty())add(item,label(tr.text,15,ink,false));}
            String state=safe(tr.status);
            boolean delivered=tr.complete&&(state.contains("✓")||state.startsWith("Delivered")||state.startsWith("Received")||state.startsWith("Ready")||(tr.file&&tr.incoming&&tr.uri!=null));
            if(!state.isEmpty())add(item,label(state,12,delivered?(surface==incoming?success:0xff14532d):quiet,false));
            if(tr.file && !tr.complete && tr.size>0 && tr.bytes>0) {
                ProgressBar progress=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);progress.setMax(1000);
                progress.setProgress((int)Math.max(0,Math.min(1000,1000d*tr.bytes/tr.size)));
                progress.setProgressTintList(android.content.res.ColorStateList.valueOf(primary));add(item,progress);
                add(item,label(bytes(tr.bytes)+" / "+bytes(tr.size),12,quiet,false));
            }
            if(tr.canAccept) {
                gap(item,6);add(item,action("Accept once",true,()->client.acceptFile(tr.key,false)));
                if(tr.chatFile){gap(item,5);add(item,action("Always accept (this session)",false,()->client.acceptFile(tr.key,true)));}
                else if(autoAcceptFiles&&!tr.directShare){for(RoomClient.Peer peer:readyPeers())if(peer.id.equals(tr.peerId)&&isRemembered(peer)){gap(item,5);add(item,action("Always accept in this room",false,()->client.acceptFile(tr.key,true)));break;}}
                gap(item,5);add(item,destructive("Decline",()->client.declineFile(tr.key)));
            }else if(tr.file&&!tr.complete){
                gap(item,5);add(item,destructive("Cancel",()->client.cancelTransfer(tr.key)));
            }
            if(tr.incoming&&!tr.file&&!safe(tr.text).isEmpty()){
                gap(item,6);add(item,action("Copy",false,()->copyText(tr.text,"DropBridge message")));
            }
            if(tr.incoming&&tr.file&&tr.complete&&tr.uri!=null){
                gap(item,6);add(item,action("Save file…",true,()->saveReceived(tr.uri,tr.name)));
                gap(item,4);add(item,action("Discard local copy",false,()->discardReceived(tr)));
            }
            transferBox.addView(item,itemSize);
        }
    }
    private static String safeFileName(String name) {
        if(name==null||name.trim().isEmpty())return "dropbridge-file";
        String result=name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]","_");
        return result.length()>180?result.substring(0,180):result;
    }
    private static String bytes(long n){
        if(n<1024)return n+" B";
        if(n<1024L*1024)return String.format(Locale.US,"%.1f KiB",n/1024.0);
        if(n<1024L*1024*1024)return String.format(Locale.US,"%.1f MiB",n/(1024.0*1024));
        return String.format(Locale.US,"%.2f GiB",n/(1024.0*1024*1024));
    }
    private List<ReceivedZip.Item> zipItems(Collection<RoomClient.Transfer> candidates){
        List<ReceivedZip.Item> items=new ArrayList<>();Set<Uri> unique=new LinkedHashSet<>();
        for(RoomClient.Transfer item:candidates){
            if(!item.complete||!item.incoming||!item.file||item.uri==null||!unique.add(item.uri))continue;
            final Uri source=item.uri;
            items.add(new ReceivedZip.Item(item.name,item.size,()->openReceived(source)));
        }
        return items;
    }
    private void addBulkDownload(LinearLayout parent,Collection<RoomClient.Transfer> candidates){
        List<ReceivedZip.Item> items=zipItems(candidates);
        if(items.isEmpty())return;
        Button bulk=action(zipExporting?"Preparing ZIP…":"Download all ("+items.size()+") · ZIP",true,()->{
            if(zipExporting||pendingZip!=null)return;
            pendingZip=items;
            try{
                String name="DropBridge-received-"+System.currentTimeMillis()+".zip";
                if(prefs.getBoolean("customSave",false)){
                    Uri destination=createInSaveTree(name,"application/zip");
                    List<ReceivedZip.Item> selected=pendingZip;pendingZip=null;exportZip(selected,destination);
                }else zipPicker.launch(name);
            }
            catch(Exception e){pendingZip=null;notifyUser("Could not open the save picker. Check the selected folder.");}
        });
        bulk.setEnabled(!zipExporting&&pendingZip==null);add(parent,bulk);gap(parent,10);
    }
    private void exportZip(List<ReceivedZip.Item> items,Uri destination){
        zipExporting=true;notifyUser("Preparing ZIP for "+items.size()+" files…");
        new Thread(()->{
            String message;
            try(OutputStream output=getContentResolver().openOutputStream(destination,"w")){
                if(output==null)throw new IllegalStateException("Could not open ZIP");
                ReceivedZip.write(output,items,(n,total)->{});
                message="Saved "+items.size()+" files in one ZIP";
            }catch(Exception e){
                boolean deleted=false;
                try{deleted=android.provider.DocumentsContract.deleteDocument(getContentResolver(),destination);}catch(Exception ignored){}
                message=deleted?"ZIP could not be saved. Original files are safe.":"ZIP incomplete. Delete the partial ZIP and try again. Original files are safe.";
            }
            final String result=message;
            ui.post(()->{zipExporting=false;notifyUser(result);fillTransfers();fillStoredFiles(client.savedFiles());});
        },"DropBridge ZIP export").start();
    }
    private void exportFile(Uri source,Uri destination) {
        if(!exportingFiles.add(source)){notifyUser("This file is already being exported.");return;}
        try {
            fileExports.execute(()->{
                String message;
                try {
                    // Report success only after both streams close successfully.
                    try(InputStream input=openReceived(source);OutputStream output=getContentResolver().openOutputStream(destination,"w")){
                        if(input==null||output==null)throw new IllegalStateException("File could not be opened");
                        byte[] buffer=new byte[65536];int n;while((n=input.read(buffer))!=-1)output.write(buffer,0,n);
                        output.flush();
                    }
                    message="File saved";
                }catch(Exception e){
                    // A document provider may leave a partial destination. Do not
                    // delete it: it may have existed before the user selected it.
                    message="Could not save the file. The destination may be partial; the original is safe.";
                }finally{exportingFiles.remove(source);}
                final String result=message;
                ui.post(()->{if(!isFinishing()&&!isDestroyed())notifyUser(result);});
            });
        }catch(java.util.concurrent.RejectedExecutionException e){
            exportingFiles.remove(source);notifyUser("Too many exports. Try again after the current export.");
        }
    }
    private InputStream openReceived(Uri source)throws Exception {
        if("file".equals(source.getScheme())){
            File actual=new File(source.getPath()).getCanonicalFile();
            File allowed=new File(getFilesDir(),"received").getCanonicalFile();
            if(!actual.getPath().startsWith(allowed.getPath()+File.separator))throw new SecurityException("Not a received file");
            return new FileInputStream(actual);
        }
        if(!"content".equals(source.getScheme())||!getPackageName().concat(".files").equals(source.getAuthority()))
            throw new SecurityException("Not a DropBridge file");
        return getContentResolver().openInputStream(source);
    }
    private void showStoredFiles() {
        storedListBox=column();storedListBox.setPadding(dp(18),dp(8),dp(18),dp(12));
        ScrollView view=new ScrollView(this);view.addView(storedListBox);
        storedDialog=dialog().setTitle("Received files").setView(view).setPositiveButton("Close",null).create();
        storedDialog.setOnDismissListener(d->{storedDialog=null;storedListBox=null;});
        fillStoredFiles(client.savedFiles());storedDialog.show();
    }
    private void fillStoredFiles(List<RoomClient.Transfer> files) {
        if(storedListBox==null)return;storedListBox.removeAllViews();
        if(files==null||files.isEmpty()){add(storedListBox,muted("No completed files stored."));return;}
        addBulkDownload(storedListBox,files);
        for(RoomClient.Transfer item:files){
            if(item.uri==null)continue;
            LinearLayout row=column();row.setPadding(dp(10),dp(10),dp(10),dp(10));row.setBackground(shape(incoming,12,0));
            add(row,label(item.name,13,text,true));add(row,muted(bytes(item.size)));
            LinearLayout controls=row();weighted(controls,action("Save file…",true,()->saveReceived(item.uri,item.name)));space(controls,7);
            weighted(controls,destructive("Discard",()->discardReceived(item)));add(row,controls);add(storedListBox,row);gap(storedListBox,7);
        }
    }
    private void discardReceived(RoomClient.Transfer tr) {
        if(tr.uri!=null&&exportingFiles.contains(tr.uri)){notifyUser("Wait for this file to finish saving.");return;}
        dialog().setTitle("Discard local copy?")
            .setMessage("This removes the copy inside DropBridge. Files you saved elsewhere are unaffected.")
            .setPositiveButton("Discard",(d,w)->{
                if(tr.uri!=null&&exportingFiles.contains(tr.uri)){notifyUser("Wait for this file to finish saving.");return;}
                if(tr.uri!=null){pendingDiscards.add(tr.uri);client.discardFile(tr.uri);}
            }).setNegativeButton("Cancel",null).show();
    }
    @Override public void onSavedFiles(List<RoomClient.Transfer> files) {
        Set<Uri> remaining=new LinkedHashSet<>();
        if(files!=null)for(RoomClient.Transfer item:files)if(item.uri!=null)remaining.add(item.uri);
        java.util.Iterator<Uri> it=pendingDiscards.iterator();
        while(it.hasNext()){
            Uri uri=it.next();
            if(!remaining.contains(uri))transfers.entrySet().removeIf(e->uri.equals(e.getValue().uri));
            else notifyUser("Could not remove the file. Try again.");
            it.remove();
        }
        fillStoredFiles(files);fillTransfers();
    }

    private static final class ChatLine {
        final String name,message,peer,scope,fileKey;final boolean own;
        ChatLine(String n,String m,boolean o,String p,String scope,String fileKey){name=n;message=m;own=o;peer=p;this.scope=scope;this.fileKey=fileKey;}
    }
    private String chatTargetLabel(){int other=0;for(Map.Entry<String,Integer> e:chatUnreadByConversation.entrySet())if(!e.getKey().equals(chatConversation))other+=e.getValue();return chatTargetName()+(other>0?" ("+other+" new)":"")+" ▾";}
    private String countLabel(String id){int count=chatUnreadByConversation.getOrDefault(id,0);return count>0?" ("+count+")":"";}
    private String chatTargetName(){
        if("all".equals(chatConversation))return "Everyone";
        for(RoomClient.Peer peer:readyPeers())if(peer.id.equals(chatConversation))return peer.name;
        return "Disconnected device";
    }
    private ArrayList<String> chatRecipients(){
        ArrayList<String> targets=new ArrayList<>();
        for(RoomClient.Peer peer:readyPeers())if("all".equals(chatConversation)||peer.id.equals(chatConversation))targets.add(peer.id);
        return targets;
    }
    private void chooseConversation(){
        ArrayList<String> names=new ArrayList<>(),ids=new ArrayList<>();names.add("Everyone"+countLabel("all"));ids.add("all");
        for(RoomClient.Peer peer:readyPeers()){names.add(peer.name+countLabel(peer.id));ids.add(peer.id);}
        dialog().setTitle("Choose conversation").setItems(names.toArray(new String[0]),(d,i)->{
            chatConversationTouched=true;chatDrafts.put(chatConversation,chatDraft);chatConversation=ids.get(i);chatUnread=0;
            chatUnreadByConversation.remove(chatConversation);chatDraft=chatDrafts.getOrDefault(chatConversation,"");
            if(chatComposer!=null)chatComposer.setText(chatDraft);if(chatTargetView!=null)chatTargetView.setText(chatTargetLabel());
            fillChat(true);updateActions();
        }).setNegativeButton("Cancel",null).show();
    }
    private void appendChat(ChatLine message) {
        chats.add(message);if(chats.size()>250)chats.remove(0);
        if(!message.own&&(!chatOpen||!chatVisible(message))){
            String key="all".equals(message.scope)?"all":message.peer;
            chatUnreadByConversation.put(key,chatUnreadByConversation.getOrDefault(key,0)+1);
            if(chatTargetView!=null)chatTargetView.setText(chatTargetLabel());
        }
        fillChat(message.own);
    }
    private void renderChatScreen() {
        // Header and recipient remain above the weighted message scroll; the composer
        // is a sibling below it, so incoming messages never push the input offscreen.
        LinearLayout target=row();target.setPadding(dp(13),0,dp(13),dp(8));
        Button back=action("Devices",false,()->switchTab(0));target.addView(back);space(target,7);
        chatUnreadByConversation.remove(chatConversation);
        Button destination=action(chatTargetLabel(),true,this::chooseConversation);destination.setContentDescription("Choose chat conversation");weighted(target,destination);chatTargetView=destination;space(target,7);
        target.addView(action("Inbox",false,()->switchTab(2)));
        // Insert before the message scroll, rather than inside it.
        root.addView(target,1,lp(MATCH,WRAP));
        chatBox=column();add(body,chatBox);
        LinearLayout composerBar=row();composerBar.setPadding(dp(11),dp(7),dp(11),dp(9));composerBar.setBackgroundColor(card);
        Button plus=action("+",false,this::openChatFilePicker);
        plus.setContentDescription("Attach chat file");composerBar.addView(plus,lp(dp(45),dp(48)));space(composerBar,6);
        chatComposer=entry("Message…",chatDraft,InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,4000);
        chatComposer.setSingleLine(true);chatComposer.setImeOptions(EditorInfo.IME_ACTION_SEND);chatComposer.setMinHeight(dp(48));chatComposer.setContentDescription("Chat message");
        chatComposer.setOnEditorActionListener((v,id,event)->{
            if(id==EditorInfo.IME_ACTION_SEND||(event!=null&&event.getKeyCode()==KeyEvent.KEYCODE_ENTER&&event.getAction()==KeyEvent.ACTION_DOWN)){sendChat();return true;}return false;
        });
        watch(chatComposer,v->{chatDraft=v;updateActions();});weighted(composerBar,chatComposer);space(composerBar,6);
        chatSendButton=action("↑",true,this::sendChat);chatSendButton.setContentDescription("Send chat message");composerBar.addView(chatSendButton,lp(dp(45),dp(48)));
        add(root,composerBar);fillChat(true);
    }
    private boolean chatVisible(ChatLine message){return "all".equals(chatConversation)?"all".equals(message.scope):"direct".equals(message.scope)&&chatConversation.equals(message.peer);}
    private boolean chatRenderPending;
    private void queueChatRender(){if(chatBox==null||chatRenderPending)return;chatRenderPending=true;ui.postDelayed(()->{chatRenderPending=false;fillChat(false);},300);}
    private void fillChat(){fillChat(false);}
    private void fillChat(boolean forceBottom) {
        if(chatBox==null||scroll==null)return;
        final ScrollView area=scroll;
        final int oldY=area.getScrollY();boolean nearBottom=chatBox.getHeight()-area.getHeight()-oldY<dp(100);
        chatBox.removeAllViews();int shown=0;
        int width=Math.max(dp(200),contentWidth()-dp(54));
        for(ChatLine message:chats){
            if(!chatVisible(message))continue;
            LinearLayout bubble=column();bubble.setPadding(dp(12),dp(8),dp(12),dp(8));bubble.setBackground(block(message.own?palette.b:incoming,14,4));bubble.setPadding(dp(12),dp(10),dp(16),dp(14));int bubbleInk=message.own?palette.ink:text;int bubbleMuted=message.own?0xff27313a:muted;
            if("all".equals(chatConversation)&&!message.own)add(bubble,label(message.name,11,muted,true));
            if(!message.fileKey.isEmpty()){
                RoomClient.Transfer tr=transfers.get(message.fileKey);if(tr==null)continue;
                add(bubble,label("📎 "+safe(tr.name),14,bubbleInk,true));add(bubble,label(bytes(tr.bytes)+" / "+bytes(tr.size)+" · "+safe(tr.status),12,bubbleMuted,false));
                if(tr.canAccept){gap(bubble,5);LinearLayout controls=row();weighted(controls,action("Accept",true,()->client.acceptFile(tr.key,false)));space(controls,5);weighted(controls,destructive("Decline",()->client.declineFile(tr.key)));add(bubble,controls);gap(bubble,4);add(bubble,action("Always accept (this session)",false,()->client.acceptFile(tr.key,true)));}
                else if(tr.incoming&&tr.complete&&tr.uri!=null){gap(bubble,5);add(bubble,action("Save file…",true,()->saveReceived(tr.uri,tr.name)));}
                else if(!tr.complete){gap(bubble,5);add(bubble,destructive("Cancel",()->client.cancelTransfer(tr.key)));}
            }else add(bubble,label(message.message,14,bubbleInk,false));
            LinearLayout.LayoutParams bp=lp((int)(width*.83f),WRAP);bp.gravity=message.own?Gravity.END:Gravity.START;bp.bottomMargin=dp(8);chatBox.addView(bubble,bp);shown++;
        }
        if(shown==0){TextView notice=muted("Start the conversation. Only selected room devices receive messages.");notice.setGravity(Gravity.CENTER);add(chatBox,notice);}
        if(forceBottom||nearBottom)area.post(()->{if(area==scroll)area.scrollTo(0,Math.max(0,body.getHeight()-area.getHeight()));});
        else area.post(()->{if(area==scroll)area.scrollTo(0,oldY);});
    }
    private void sendChat() {
        ArrayList<String> target=chatRecipients();String message=chatDraft.trim();if(message.isEmpty()||target.isEmpty())return;
        boolean all="all".equals(chatConversation);client.sendChat(target,message,all);
        appendChat(new ChatLine("You",message,true,chatConversation,all?"all":"direct",""));
        chatDraft="";if(chatComposer!=null)chatComposer.setText("");updateActions();
    }

    private void askLeave() {
        dialog().setTitle(inRoom?"Leave this private room?":"Cancel connection?")
                .setMessage(host?"Leaving ends the room for connected devices.":"You can join again with a fresh invitation or remembered host PIN.")
                .setPositiveButton("Leave",(d,w)->leaveNow()).setNegativeButton("Stay",null).show();
    }
    private void leaveNow() {
        if(verificationDialog!=null){verificationDialog.dismiss();verificationDialog=null;}
        autoHostPending=false;session.endRoom();offlineHosting=hotspotJoining=openingRoom=false;hotspotSsid=hotspotPassword=offlineStatus="";
        clearRoomState();cancelRoomNotification();status="Disconnected";detail="";render();
    }
    private void clearRoomState() {
        inRoom=host=chatOpen=false;historySeenThisRoom.clear();awaitExternalHost=false;directSharePeer=pendingExternalPeer="";externalPeerGeneration++;pickerAutoArmed=chatPickerAutoArmed=false;nearbyVisible=false;qrExpanded=true;chatConversation="all";chatConversationTouched=false;chatUnreadByConversation.clear();chatDrafts.clear();activeInvite=roomCode=roomPin=trustedPin=verification="";
        qrBitmap=null;qrValue="";peers.clear();requests.clear();requestRemember.clear();selected.clear();recipientTouched=false;transfers.clear();chats.clear();sounded.clear();chatUnread=0;chatDraft="";
        tab=1;clipboardSend=clipboardReceive=clipboardWords=false;clipboardNote="";clipboardSendScope.clear();clipboardReceiveScope.clear();stopClipboardWatcher();
    }

    private boolean recipientTouched;
    @Override public void onState(String state) {
        // RoomClient resets the previous session before beginning a new one.
        // Ignore that initial reset; otherwise starting an offline room would close its hotspot.
        if(openingRoom&&"Disconnected".equalsIgnoreCase(state))return;
        if("Connecting".equalsIgnoreCase(state))openingRoom=false;
        String previous=status;status=safe(state);detail="";
        if("Disconnected".equalsIgnoreCase(status)){
            awaitExternalHost=false;directSharePeer=pendingExternalPeer="";externalPeerGeneration++;
            if(inRoom){clearRoomState();cancelRoomNotification();hotspotSsid=hotspotPassword="";}if(offlineHosting&&!"Disconnected".equalsIgnoreCase(previous)){nearby.stop();offlineHosting=false;}
            if(!"Disconnected".equalsIgnoreCase(previous))render();
        }else if(!inRoom){
            if(!previous.equals(status))render();
        }else{
            fillConnection();fillRecipients();updateActions();syncClipboardWatcher(false);
        }
        if(topStatus!=null)topStatus.setText(inRoom?statusText():displayName+" · "+statusText());
    }
    @Override public void onError(String reason) {
        detail=safe(reason);notifyUser(reason);
        if(openingRoom){openingRoom=false;status="Disconnected";if(offlineHosting){nearby.stop();offlineHosting=false;}render();}
        if(topStatus!=null)topStatus.setText(inRoom?statusText():displayName+" · "+statusText());
        if(roomStateView!=null)roomStateView.setText(statusText());
    }
    @Override public void onRoom(String invitation,boolean isHost) {
        boolean already=inRoom;
        activeInvite=safe(invitation);host=isHost;inRoom=true;
        if(!activeInvite.isEmpty()&&activeInvite.contains("#join="))base=activeInvite.substring(0,activeInvite.indexOf("/#join=")>0?activeInvite.indexOf("/#join="):activeInvite.indexOf("#join="));
        if(!already){
            if(externalFileReview&&!files.isEmpty())setModeInternal("Normal");
            if(externalTextReview&&!shareDraft.isEmpty()&&"Chat".equals(mode))setModeInternal("Normal");
            tab=host?0:1;chatOpen=!host&&"Chat".equals(mode);render();
            if(host&&offlineHosting&&nearbyVisible&&!nearby.setNearbyVisible(foreground)){nearbyVisible=false;notifyUser("Could not make this room visible.");fillInvite();}
            updateRoomNotification();
        }
        else {fillConnection();fillInvite();updateActions();}
        maybeOfferPairedShare();
    }
    private void connectedPulse(String name) {
        if(!foreground||isFinishing()||isDestroyed())return;
        View content=findViewById(android.R.id.content);
        if(!(content instanceof FrameLayout))return;
        FrameLayout parent=(FrameLayout)content;
        TextView chip=label("✓  Connected · "+safe(name),15,palette.ink,true);
        chip.setGravity(Gravity.CENTER);chip.setPadding(dp(18),dp(11),dp(18),dp(11));
        chip.setBackground(block(palette.a,28,3));chip.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        FrameLayout.LayoutParams lp=new FrameLayout.LayoutParams(-2,-2,Gravity.TOP|Gravity.CENTER_HORIZONTAL);lp.topMargin=dp(48);
        parent.addView(chip,lp);
        boolean animate=Build.VERSION.SDK_INT<26||android.animation.ValueAnimator.areAnimatorsEnabled();
        if(animate){chip.setAlpha(0f);chip.setScaleX(.92f);chip.setScaleY(.92f);chip.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).start();}
        ui.postDelayed(()->{if(chip.getParent()==parent)parent.removeView(chip);},1100);
    }
    @Override public void onPeers(List<RoomClient.Peer> list) {
        Set<String> previouslyReady=new LinkedHashSet<>();
        for(RoomClient.Peer p:peers)if(p.ready)previouslyReady.add(p.id);
        peers.clear();if(list!=null)peers.addAll(list);
        if(inRoom)recordDeviceHistory(peers);
        if(inRoom)for(RoomClient.Peer p:peers)if(p.ready&&!previouslyReady.contains(p.id)){connectedPulse(p.name);break;}
        Set<String> present=new LinkedHashSet<>();for(RoomClient.Peer p:peers)present.add(p.id);
        selected.retainAll(present);
        if(!recipientTouched&&selected.isEmpty())for(RoomClient.Peer p:peers)if(p.ready){selected.add(p.id);break;}
        if(!chatConversationTouched&&chats.isEmpty()&&!readyPeers().isEmpty()){
            chatConversation=readyPeers().size()==1?readyPeers().get(0).id:"all";
        }
        fillConnection();fillPeers();fillRecipients();if(chatTargetView!=null)chatTargetView.setText(chatTargetLabel());updateActions();syncClipboardWatcher(false);
        if(!directSharePeer.isEmpty()&&!hasReadyPeer(directSharePeer))directSharePeer="";
        maybeOfferPairedShare();
    }
    @Override public void onRequests(List<RoomClient.JoinRequest> list) {
        int old=requests.size();requests.clear();if(list!=null)requests.addAll(list);Set<String> active=new LinkedHashSet<>();for(RoomClient.JoinRequest request:requests)active.add(request.id);requestRemember.keySet().retainAll(active);fillRequests();
        if(devicesTab!=null)devicesTab.setText("Devices"+(requests.isEmpty()?"":" ("+requests.size()+")"));
        if(requests.size()>old){ping();if((tab!=0||chatOpen)&&inRoom)notifyUser("New connection request. Open Devices to approve.");}
    }
    @Override public void onShortCode(String code,String pin,int seconds) {
        roomCode=safe(code);roomPin=safe(pin);long expiry=System.currentTimeMillis()+Math.max(1,seconds)*1000L;shortExpiresAt=expiry;fillCodes();
        ui.postDelayed(()->{if(shortExpiresAt==expiry){roomCode=roomPin="";fillCodes();}},Math.max(1,seconds)*1000L);
    }
    @Override public void onTrustedPin(String pin) {trustedPin=safe(pin);fillCodes();}
    @Override public void onVerification(String sas) {
        if(safe(sas).isEmpty()||safe(sas).equals(verification))return;
        verification=sas; if(isFinishing())return;
        if(verificationDialog!=null)verificationDialog.dismiss();
        verificationDialog=dialog().setTitle("Verify your connection")
                .setMessage("Check this number on the other device:\n\n"+sas+"\n\nContinue only if both match.")
                .setPositiveButton("Numbers match",(d,w)->{verification="";session.confirmVerification(true);verificationDialog=null;})
                .setNegativeButton("Cancel",(d,w)->{verification="";session.confirmVerification(false);verificationDialog=null;})
                .setCancelable(false).create();
        verificationDialog.show();
    }
    @Override public void onTransfer(RoomClient.Transfer transfer) {
        if(transfer==null||transfer.key==null)return;
        RoomClient.Transfer before=transfers.put(transfer.key,transfer);
        if(before==null&&transfer.chat&&!transfer.file&&transfer.incoming)appendChat(new ChatLine(transfer.peerName,transfer.text,false,transfer.peerId,transfer.chatScope,""));
        if(before==null&&transfer.chatFile)appendChat(new ChatLine(transfer.peerName,"",!transfer.incoming,transfer.peerId,transfer.chatScope,transfer.key));
        else if(transfer.chatFile&&chatOpen)queueChatRender();
        if(before==null&&inRoom&&autoTransfers&&transfer.incoming&&transfer.file){
            tab=2;chatOpen=false;hideKeyboard();render();
        }
        if(transfer.incoming&&transfer.file&&(transfer.canAccept||transfer.complete)&&sounded.add(transfer.key)){
            ping();if(tab!=2&&!transfer.chatFile)notifyUser("Incoming file. Open Inbox.");
        }
        // Keep received files and outstanding transfers; trim completed text history only.
        if(transfers.size()>150){
            java.util.Iterator<Map.Entry<String,RoomClient.Transfer>> it=transfers.entrySet().iterator();
            while(transfers.size()>150&&it.hasNext()){
                RoomClient.Transfer first=it.next().getValue();if(first.complete&&!first.chatFile&&(!first.file||!first.incoming))it.remove();
            }
        }
        queueTransferRender();
    }
    @Override public void onText(String name,String message,boolean clipboard,boolean chat) {
        ping();
        if(chat){
            if(!chatOpen){chatUnread++;if(chatBadge!=null)chatBadge.setText("Chat ("+chatUnread+")");}
        }else if(tab!=2||chatOpen)notifyUser(clipboard?"New clipboard message. Open Inbox to copy.":"New text received. Open Inbox.");
    }
    @Override public void onRemembered(List<RoomClient.Remembered> list) {
        remembered.clear();if(list!=null)remembered.addAll(list);fillRemembered(homeTrustBox,true);fillRemembered(trustBox,false);fillPeers();fillConnection();fillRecipients();syncClipboardWatcher(false);
        if(deviceIdView!=null){String id=safe(client.deviceId());if(!id.isEmpty())deviceIdView.setText("Device ID: "+id.substring(0,Math.min(12,id.length())));}
    }
    @Override public void onOfflineStatus(String message) {
        offlineStatus=safe(message);if(nearbyStatusView!=null)nearbyStatusView.setText(offlineStatus);
    }
    @Override public void onOfflineReady(String origin,String ssid,String password) {
        if(autoHostPending){autoHostPending=false;status="Disconnected";detail="";}
        hotspotSsid=safe(ssid);hotspotPassword=safe(password);offlineHosting=true;offlineStatus="Local network ready";
        if(!inRoom&&!busy())startRoom(origin);
    }
    @Override public void onOfflineError(String message) {
        offlineHosting=hotspotJoining=false;offlineStatus=safe(message);notifyUser(message);
        if(!inRoom)render();
    }
}
