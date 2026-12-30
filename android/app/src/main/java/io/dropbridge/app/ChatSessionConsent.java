package io.dropbridge.app;

/** A grant belongs only to the authenticated peer object in the live room. */
final class ChatSessionConsent {
    private boolean direct,group;
    boolean allows(String scope) { return "all".equals(scope)?group:"direct".equals(scope)&&direct; }
    void allow(String scope) { if("all".equals(scope))group=true;else if("direct".equals(scope))direct=true; }
    void clear() { direct=group=false; }
}
