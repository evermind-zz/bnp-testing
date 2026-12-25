package org.schabi.newpipe;

import com.github.bravepipeproject.skipproviders.segments.cache.CachePolicy;
import com.github.bravepipeproject.skipproviders.segments.provider.MuxCutProvider;
import com.github.bravepipeproject.skipproviders.segments.provider.SkipProviders;

import org.schabi.newpipe.brave.feature.sponsorblock.SkipSegmentCache;
import org.schabi.newpipe.brave.bus.BraveSharedPrefsListenerToEventsBridge;
import org.schabi.newpipe.extractor.ServiceList;

import androidx.preference.PreferenceManager;

public class BraveCommonApp extends BraveApp {
    private BraveExtractorSettings extractorSettings;

    // keep a reference otherwise the listener will be garbage collected
    // sharedpreferences-onsharedpreferencechangelistener-not-being-called-consistently
    // -> https://stackoverflow.com/questions/2542938
    //
    private BraveSharedPrefsListenerToEventsBridge onPrefsChangeListener;

    @Override
    public void onCreate() {
        super.onCreate();
        extractorSettings = new BraveExtractorSettings(this);
        extractorSettings.initExtractorConfig();
        SkipProviders.registerServiceId(
                ServiceList.Rumble.getServiceId(), new MuxCutProvider());
        SkipProviders.setCache(new SkipSegmentCache(), CachePolicy.DEFAULT);
        onPrefsChangeListener = new BraveSharedPrefsListenerToEventsBridge(getApplicationContext());

        PreferenceManager.getDefaultSharedPreferences(getApplicationContext())
                .registerOnSharedPreferenceChangeListener(onPrefsChangeListener);
    }

    public BraveExtractorSettings getExtractorSettings() {
        return extractorSettings;
    }
}
