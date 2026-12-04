package tw.nekomimi.nekogram.helpers;

import android.app.Activity;
import android.content.SharedPreferences;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;

import tw.nekomimi.nekogram.NekoConfig;

// UI refactor phase 1, fix batch: single shared implementation of the
// UiMode -> theme glue, used by the appearance-settings popup callback and
// by the launch sync in LaunchActivity. Before this batch the glue lived
// only in the settings callback, so the Mail / Forum themes (which carry
// most of the modes' visuals) were never applied unless the user opened
// settings and re-picked the mode -- the app looked almost unchanged.
//
// The pin order below is the crash fix from UI-PHASE1-CRASH-DIAG.md 2.7:
// Theme.setCurrentNightTheme() is NOT a plain setter -- when the currently
// displayed theme is the old night theme it immediately calls
// applyDayNightThemeMaybe(true), which could start an animated background
// re-apply of the mode theme that then raced the synchronous applyTheme()
// for the day slot (plus the settings page's rebuildAllFragmentViews).
// Running applyTheme() FIRST makes currentTheme the mode theme, so the
// trailing setCurrentNightTheme() sees currentTheme != currentNightTheme
// (or, if the night slot already held the mode theme, an equal-darkness
// no-op) and its side effect cannot fire. saveAutoNightThemeConfig() runs
// after the night-slot assignment so the persisted "nighttheme" key names
// the mode theme (turnOffAutoNight() also saves, but with the old value).
public class UiModeThemeHelper {

    public static Theme.ThemeInfo themeForMode(int mode) {
        switch (mode) {
            case NekoConfig.UI_MODE_MAIL:
                return Theme.getTheme("Mail");
            case NekoConfig.UI_MODE_FORUM:
                return Theme.getTheme("Forum");
            case NekoConfig.UI_MODE_ORIGINAL:
                return Theme.getTheme("Day");
            default:
                // SOCIAL / DOCS are phase 2: the value is stored, no theme change.
                return null;
        }
    }

    // Pins the mode theme into BOTH theme slots (day via applyTheme, night
    // via setCurrentNightTheme) and turns auto-night off -- the stock theme
    // picker's own mechanism -- so checkAutoNightThemeConditions() cannot
    // swap the mode theme back out for the stored day/night pair. ORIGINAL
    // pins the built-in "Day" theme the same way; the theme the user had
    // before switching modes is not tracked, so there is nothing to restore.
    // fragment is only used for the auto-night-off bulletin and may be null
    // (launch sync), in which case the bulletin-less overload is used.
    public static void applyUiModeTheme(BaseFragment fragment, int mode) {
        Theme.ThemeInfo themeInfo = themeForMode(mode);
        if (themeInfo == null) {
            return;
        }
        if (fragment != null) {
            Theme.turnOffAutoNight(fragment);
        } else {
            Theme.turnOffAutoNight(null, null);
        }
        Theme.applyTheme(themeInfo);
        Theme.setCurrentNightTheme(themeInfo);
        Theme.saveAutoNightThemeConfig();
        // The stock picker records every pick in the themeconfig
        // "lastDayTheme" / "lastDarkTheme" keys (ThemesHorizontalListCell),
        // which theme loading and the chat-theme sheets read back as the
        // day/night pair. The mode theme occupies both slots, so both keys
        // name it; otherwise the pair stays at whatever was picked before
        // the mode era and disagrees with the pinned slots.
        SharedPreferences themeConfig = ApplicationLoader.applicationContext.getSharedPreferences("themeconfig", Activity.MODE_PRIVATE);
        themeConfig.edit()
                .putString("lastDayTheme", themeInfo.getKey())
                .putString("lastDarkTheme", themeInfo.getKey())
                .apply();
    }

    // Launch sync (LaunchActivity.onCreate, after Theme's static theme
    // loading has completed and before the chat/dialog resources and the
    // fragment stack are created): if a MAIL / FORUM mode is stored but the
    // loaded theme pair is not the mode theme -- e.g. right after upgrading
    // to the phase-1 build, when themeconfig still restores the pre-refactor
    // theme -- pin the mode theme once, through the same safe order as a
    // manual mode switch. The mode is the source of truth (diag report
    // 1.5, option A, matching the "default MAIL" decision): ORIGINAL and
    // SOCIAL / DOCS never touch the theme at launch.
    //
    // No-flicker criterion: the pin runs only when
    //     Theme.getCurrentTheme() != modeTheme || Theme.getCurrentNightTheme() != modeTheme
    // (ThemeInfo instances are themesDict singletons, so reference equality
    // is the identity check). Once pinned, both slots hold the mode theme,
    // the stored "theme" / "nighttheme" keys restore exactly that pair on
    // the next cold start, the criterion is false and nothing is applied --
    // no repeated apply, no flash on ordinary cold starts.
    public static void syncUiModeThemeOnLaunch() {
        int mode = NekoConfig.uiMode;
        if (mode != NekoConfig.UI_MODE_MAIL && mode != NekoConfig.UI_MODE_FORUM) {
            return;
        }
        Theme.ThemeInfo themeInfo = themeForMode(mode);
        if (themeInfo == null) {
            return;
        }
        if (Theme.getCurrentTheme() == themeInfo && Theme.getCurrentNightTheme() == themeInfo) {
            return;
        }
        applyUiModeTheme(null, mode);
    }
}
