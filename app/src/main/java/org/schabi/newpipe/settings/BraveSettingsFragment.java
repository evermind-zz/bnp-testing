package org.schabi.newpipe.settings;

import android.os.Bundle;
import android.widget.Toast;

import com.github.logviewer.LogcatActivity;

import org.schabi.newpipe.App;
import org.schabi.newpipe.R;
import org.schabi.newpipe.brave.feature.logcat.BraveLogcatUiSetup;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import androidx.annotation.NonNull;
import androidx.preference.Preference;

public class BraveSettingsFragment extends BasePreferenceFragment {
    @Override
    public void onCreatePreferences(final Bundle savedInstanceState, final String rootKey) {
        addPreferencesFromResourceRegistry();
        setupLogcatViewer();
        setupSabrPreferences();
    }

    @Override
    public boolean onPreferenceTreeClick(@NonNull final Preference preference) {
        App.getInstance().getExtractorSettings().initExtractorConfig();
        return super.onPreferenceTreeClick(preference);
    }

    private void setupSabrPreferences() {
        final Preference enabledPref = findPreference(requireContext().getString(
                R.string.sabr_enabled_key));
        if (enabledPref != null) {
            enabledPref.setOnPreferenceChangeListener((preference, newValue) -> {
                if (Boolean.TRUE.equals(newValue)) {
                    Toast.makeText(preference.getContext(),
                            R.string.sabr_enabled_toast, Toast.LENGTH_LONG).show();
                }
                return true;
            });
        }
        final Preference alwaysPref = findPreference(requireContext().getString(
                R.string.sabr_always_key));
        if (alwaysPref != null) {
            alwaysPref.setOnPreferenceChangeListener((preference, newValue) -> {
                if (Boolean.TRUE.equals(newValue)) {
                    Toast.makeText(preference.getContext(),
                            R.string.sabr_always_toast, Toast.LENGTH_LONG).show();
                }
                return true;
            });
        }
    }

    private void setupLogcatViewer() {
        final List<Pattern> logcatExcludeRules = new ArrayList<>();
        logcatExcludeRules.add(Pattern.compile(".*ViewRootImpl.*PopupWindow.*Relayout.*"));

        final Preference pref = findPreference(requireContext().getString(
                R.string.brave_settings_debug_logcat_viewer_key));
        if (null != pref) {
            pref.setOnPreferenceClickListener(preference -> {
                        BraveLogcatUiSetup.INSTANCE.setLogcatOutputFileFormat();
                        LogcatActivity.Companion.start(
                                requireContext(),
                                logcatExcludeRules
                        );
                        return true;
                    }
            );
        }
    }
}
