package spw.cue;

import com.moriafly.salt.ui.popup.MenuEntry;
import com.moriafly.salt.ui.popup.PopupMenuScope;
import com.moriafly.salt.ui.popup.PopupMenuScopeKt;
import com.moriafly.salt.ui.popup.PopupState;
import java.lang.reflect.Modifier;
import kotlin.Unit;
import kotlin.jvm.functions.Function1;

/** Build into a separate SaltUI scope so a CUE-only menu never publishes file operations. */
final class NativeRemovalAction {
    static boolean copy(PopupMenuScope target, PopupState removal, Function1<PopupMenuScope, Unit> build) {
        MenuEntry.Action found = null;
        for (var entry : PopupMenuScopeKt.buildMenuEntries(build)) {
            if (!(entry instanceof MenuEntry.Action action) || !opens(action, removal)) continue;
            if (found != null) return false;
            found = action;
        }
        if (found == null) return false;
        target.item(found.getText(), found.getOnClick(), found.getRowModifier(), found.getLeadingIcon(),
                found.getTrailingContent(), found.getEnabled(), found.getCloseOnClick());
        return true;
    }

    // Match the exact dialog state, never a translated label or the item's position.
    private static boolean opens(MenuEntry.Action action, PopupState removal) {
        var click = action.getOnClick();
        try {
            var fields = click.getClass().getDeclaredFields();
            return fields.length == 1 && !Modifier.isStatic(fields[0].getModifiers())
                    && fields[0].getType() == PopupState.class && fields[0].trySetAccessible()
                    && fields[0].get(click) == removal;
        } catch (IllegalAccessException | SecurityException unavailable) {
            return false;
        }
    }
}
