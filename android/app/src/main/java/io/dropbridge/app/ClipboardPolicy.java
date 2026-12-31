package io.dropbridge.app;

import java.util.Locale;

/** Best-effort filter for explicitly enabled foreground clipboard sync. */
public final class ClipboardPolicy {
    private ClipboardPolicy() {}
    public static boolean safe(String input,boolean includeWords){
        if(input==null||input.length()>16000)return false;
        String s=input.trim();if(s.isEmpty())return false;
        String lower=s.toLowerCase(Locale.US);
        if(lower.matches("(?s).*(password|passwd|passphrase|private key|secret|token|api[_ -]?key|otp|verification code|recovery code|authorization|bearer).*"))return false;
        if(s.matches("[0-9]{4,16}")||s.matches("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")||s.matches("[A-Za-z0-9+/=_-]{24,}"))return false;
        if(lower.startsWith("http://")||lower.startsWith("https://")){
            if(s.contains("#join=")||s.contains("?")||s.contains("@"))return false;
            return true;
        }
        String[] parts=s.split("\\s+");
        if(parts.length==1)return includeWords&&s.length()<=24&&s.matches("[\\p{L}]+");
        for(String part:parts)if(part.matches("[A-Za-z0-9+/=_-]{28,}"))return false;
        return true;
    }
}
