package io.dropbridge.app;

import java.util.Collection;
import java.util.LinkedHashSet;

/** Pure rules for sender-side attachment automation. Receiver policy is separate. */
final class AutomaticSendPolicy {
    private AutomaticSendPolicy() {}
    static boolean sameTargets(Collection<String> intended, Collection<String> current) {
        return intended!=null&&current!=null&&!intended.isEmpty()
            && intended.size()==current.size()
            && new LinkedHashSet<>(intended).equals(new LinkedHashSet<>(current));
    }
    static boolean mayAutoSend(Collection<String> selected,int readyCount,boolean explicitlySelected) {
        return selected!=null&&!selected.isEmpty()&&selected.size()<=readyCount
            && (explicitlySelected||readyCount==1&&selected.size()==1);
    }
}
