package io.dropbridge.app;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import androidx.core.content.FileProvider;
import java.io.*;
import java.net.URI;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import okhttp3.*;
import org.json.JSONArray;
import org.json.JSONObject;

/** User-initiated installs only. APK identity is checked against the installed
 * application before passing a narrowly shared cache file to Android's installer. */
final class AppUpdates {
    private static final String REPO="Samandar962571/dropbridge";
    private static final String API="https://api.github.com/repos/"+REPO+"/releases/latest";
    private static final long MAX_APK=300L*1024*1024;
    private static final Set<String> HOSTS=new HashSet<>(Arrays.asList("api.github.com","github.com",
            "release-assets.githubusercontent.com","objects.githubusercontent.com","github-releases.githubusercontent.com"));
    private final Context app;
    private static final ExecutorService worker=Executors.newSingleThreadExecutor();
    private static final OkHttpClient http=new OkHttpClient.Builder().followRedirects(false)
            .connectTimeout(20,TimeUnit.SECONDS).readTimeout(45,TimeUnit.SECONDS).build();
    static final class Release {
        final String tag,version;
        Release(String tag){this.tag=tag;version=tag.startsWith("v")?tag.substring(1):tag;}
    }
    interface Result<T>{void done(T value,Exception error);}
    interface Progress{void update(long bytes,long total);}
    AppUpdates(Context ctx){app=ctx.getApplicationContext();}
    static long versionCode(String value){
        if(value==null||!value.matches("v?[0-9]{1,6}\\.[0-9]{1,3}\\.[0-9]{1,3}"))throw new IllegalArgumentException("Invalid stable version");
        String[] a=value.replaceFirst("^v","").split("\\.");
        return Long.parseLong(a[0])*1000000L+Long.parseLong(a[1])*1000L+Long.parseLong(a[2]);
    }
    private Response get(String url)throws IOException {
        for(int i=0;i<6;i++){
            URI u;
            try{u=URI.create(url);}catch(Exception e){throw new IOException("Invalid update URL",e);}
            if(!"https".equals(u.getScheme())||!HOSTS.contains(u.getHost())||u.getUserInfo()!=null||
                    (u.getPort()!=-1&&u.getPort()!=443))throw new IOException("Unexpected update host");
            Response r=http.newCall(new Request.Builder().url(url).header("User-Agent","DropBridge-Updater").build()).execute();
            if(r.isRedirect()){
                String loc=r.header("Location");r.close();
                if(loc==null)throw new IOException("Invalid redirect");
                url=u.resolve(loc).toString();continue;
            }
            if(!r.isSuccessful()||r.body()==null){r.close();throw new IOException("Update service unavailable");}
            return r;
        }
        throw new IOException("Too many redirects");
    }
    void check(Result<Release> callback){
        worker.execute(()->{
            try{
                byte[] bytes;
                try(Response r=get(API);InputStream in=r.body().byteStream()){
                    ByteArrayOutputStream out=new ByteArrayOutputStream();copy(in,out,1024*1024,null,0);bytes=out.toByteArray();
                }
                JSONObject j=new JSONObject(new String(bytes,java.nio.charset.StandardCharsets.UTF_8));
                String tag=j.getString("tag_name");Release result=null;
                if(!j.optBoolean("draft")&&!j.optBoolean("prerelease")&&versionCode(tag)>versionCode(BuildConfig.VERSION_NAME)){
                    JSONArray assets=j.getJSONArray("assets");boolean found=false;
                    for(int i=0;i<assets.length();i++)if("DropBridge-Android.apk".equals(assets.getJSONObject(i).optString("name")))found=true;
                    if(found)result=new Release(tag);
                }
                callback.done(result,null);
            }catch(Exception e){callback.done(null,e);}
        });
    }
    private static long copy(InputStream in,OutputStream out,long limit,Progress progress,long total)throws IOException{
        byte[] b=new byte[256*1024];long n=0;int count;
        while((count=in.read(b))!=-1){n+=count;if(n>limit)throw new IOException("Update exceeds size limit");out.write(b,0,count);if(progress!=null)progress.update(n,total);}
        return n;
    }
    void download(Release release,Progress progress,Result<File> callback){
        worker.execute(()->{
            File tmp=null;
            try{
                if(versionCode(release.tag)<=versionCode(BuildConfig.VERSION_NAME))throw new IOException("Not a newer version");
                File dir=new File(app.getCacheDir(),"updates");if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException("Cannot create update cache");
                tmp=File.createTempFile("update-",".part",dir);
                String url="https://github.com/"+REPO+"/releases/download/"+release.tag+"/DropBridge-Android.apk";
                try(Response r=get(url);InputStream in=r.body().byteStream();FileOutputStream out=new FileOutputStream(tmp)){
                    long total=r.body().contentLength();if(total>MAX_APK)throw new IOException("Update too large");
                    copy(in,out,MAX_APK,progress,total);out.getFD().sync();
                }
                verify(tmp,release.version);
                File dest=new File(dir,"DropBridge-Android.apk");
                if(dest.exists()&&!dest.delete())throw new IOException("Cannot replace cached update");
                if(!tmp.renameTo(dest))throw new IOException("Cannot save update");
                tmp=null;callback.done(dest,null);
            }catch(Exception e){if(tmp!=null)tmp.delete();callback.done(null,e);}
        });
    }
    private PackageInfo info(String archive)throws Exception{
        PackageManager pm=app.getPackageManager();
        int flags=Build.VERSION.SDK_INT>=28?PackageManager.GET_SIGNING_CERTIFICATES:PackageManager.GET_SIGNATURES;
        PackageInfo p=archive==null?pm.getPackageInfo(app.getPackageName(),flags):pm.getPackageArchiveInfo(archive,flags);
        if(p==null)throw new IOException("Invalid APK");return p;
    }
    private Signature[] signers(PackageInfo p){
        return Build.VERSION.SDK_INT>=28&&p.signingInfo!=null?p.signingInfo.getApkContentsSigners():p.signatures;
    }
    private long code(PackageInfo p){return Build.VERSION.SDK_INT>=28?p.getLongVersionCode():p.versionCode;}
    void verify(File file,String expected)throws Exception{
        PackageInfo installed=info(null),candidate=info(file.getAbsolutePath());
        if(!app.getPackageName().equals(candidate.packageName)||code(candidate)<=code(installed)||
                !expected.equals(candidate.versionName))throw new IOException("Incompatible update");
        Signature[] a=signers(installed),b=signers(candidate);
        if(a==null||b==null||a.length!=1||b.length!=1||
                !MessageDigest.isEqual(a[0].toByteArray(),b[0].toByteArray()))throw new IOException("Signing certificate does not match");
    }
    Intent installIntent(File file,String version)throws Exception{
        File dir=new File(app.getCacheDir(),"updates").getCanonicalFile();
        if(!file.getCanonicalFile().getParentFile().equals(dir))throw new IOException("Invalid update location");
        verify(file,version);
        Uri uri=FileProvider.getUriForFile(app,app.getPackageName()+".files",file);
        return new Intent(Intent.ACTION_VIEW).setDataAndType(uri,"application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    }
}
