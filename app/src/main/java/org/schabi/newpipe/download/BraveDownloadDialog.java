package org.schabi.newpipe.download;

import android.os.Handler;
import android.os.Looper;

import org.schabi.newpipe.R;

import android.content.Context;
import android.view.MenuItem;
import android.view.View;

import org.schabi.newpipe.databinding.DownloadDialogBinding;
import org.schabi.newpipe.extractor.ServiceList;
import org.schabi.newpipe.extractor.stream.Stream;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.VideoStream;
import org.schabi.newpipe.streams.io.StoredFileHelper;
import com.github.bravepipeproject.skipproviders.segments.SegmentFetchResult;
import com.github.bravepipeproject.skipproviders.segments.VideoSegment;

import org.schabi.newpipe.util.SponsorBlockUtils;

import java.util.ArrayList;
import java.util.List;

import androidx.appcompat.widget.TooltipCompat;
import androidx.fragment.app.DialogFragment;
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.disposables.Disposable;
import io.reactivex.rxjava3.schedulers.Schedulers;
import us.shandian.giga.get.MissionRecoveryInfo;
import us.shandian.giga.service.DownloadManagerService;

import static org.schabi.newpipe.extractor.stream.DeliveryMethod.HLS;
import static org.schabi.newpipe.ktx.ViewUtils.animate;
import static org.schabi.newpipe.util.ListHelper.getStreamsOfSpecifiedDelivery;

public abstract class BraveDownloadDialog extends DialogFragment {

    private VideoSegment[] segments;

    private final Handler segmentFetchHandler = new Handler(Looper.getMainLooper());
    private DownloadDialogBinding segmentFetchBinding;
    private int segmentFetchLabelRes;
    private int segmentFetchDotCount;
    private boolean segmentFetchRunning;

    private final Runnable segmentFetchTicker = new Runnable() {
        @Override
        public void run() {
            if (!segmentFetchRunning || segmentFetchBinding == null
                    || !isAdded() || getContext() == null) {
                segmentFetchRunning = false;
                segmentFetchHandler.removeCallbacks(this);
                segmentFetchBinding = null;
                return;
            }

            segmentFetchDotCount = (segmentFetchDotCount + 1) % 3;
            final String dots = "...".substring(0, segmentFetchDotCount + 1);
            segmentFetchBinding.sponsorCutCheckbox.setText(
                    getString(
                            R.string.segment_fetching_with_dots,
                            getString(segmentFetchLabelRes),
                            dots));
            segmentFetchHandler.postDelayed(this, 400);
        }
    };

    private void startSegmentFetching(
            final DownloadDialogBinding dialogBinding,
            final int labelRes
    ) {
        segmentFetchBinding = dialogBinding;
        segmentFetchLabelRes = labelRes;
        segmentFetchRunning = true;
        segmentFetchDotCount = 0;

        dialogBinding.sponsorCutCheckbox.setVisibility(View.VISIBLE);
        dialogBinding.sponsorCutCheckbox.setEnabled(false);
        dialogBinding.sponsorCutCheckbox.setAlpha(0.5f);
        dialogBinding.sponsorCutCheckbox.setChecked(false);
        dialogBinding.sponsorCutCheckbox.setText(labelRes);
        segmentFetchHandler.postDelayed(segmentFetchTicker, 400);
    }

    private void stopSegmentFetching() {
        segmentFetchRunning = false;
        segmentFetchHandler.removeCallbacks(segmentFetchTicker);
        if (segmentFetchBinding != null) {
            segmentFetchBinding.sponsorCutCheckbox.setAlpha(1f);
        }
    }

    private Disposable segmentsDisposable;

    protected List<VideoStream> braveAddHlsStreams(
            final StreamInfo info,
            final List<VideoStream> videoStreams) {
        videoStreams.addAll(getStreamsOfSpecifiedDelivery(info.getVideoStreams(), HLS));

        return videoStreams;
    }

    protected boolean braveIsHlsStream(
            final Stream selectedStream) {
        return selectedStream.getDeliveryMethod() == HLS;
    }

    @Override
    public void onDestroyView() {
        if (segmentsDisposable != null) {
            segmentsDisposable.dispose();
            segmentsDisposable = null;
        }

        segmentFetchRunning = false;
        segmentFetchHandler.removeCallbacks(segmentFetchTicker);
        segmentFetchBinding = null;

        super.onDestroyView();
    }

    // SponsorBlock related methods
    protected void braveSponsorBlockCheckForSegments(
            final StreamInfo currentInfo,
            final MenuItem okButton,
            final DownloadDialogBinding dialogBinding
    ) {
        final int serviceId = currentInfo.getServiceId();
        final boolean rumble = serviceId == ServiceList.Rumble.getServiceId();
        if (!rumble && serviceId != ServiceList.YouTube.getServiceId()) {
            return;
        }

        startSegmentFetching(
                dialogBinding,
                rumble
                        ? R.string.muxcut_fetching_segments
                        : R.string.sponsorblock_fetching_segments
        );
        showLoading(dialogBinding);
        okButton.setEnabled(false);

        final Context context = getContext();
        segmentsDisposable = Single.fromCallable(
                        () -> SponsorBlockUtils.fetchSegments(context, currentInfo))
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe(
                        result -> applySegmentResult(
                                okButton, dialogBinding, rumble, result),
                        ignored -> applySegmentError(
                                okButton, dialogBinding, rumble)
                );
    }

    private void applySegmentResult(
            final MenuItem okButton,
            final DownloadDialogBinding dialogBinding,
            final boolean muxCut,
            final SegmentFetchResult result
    ) {
        stopSegmentFetching();

        if (result.status == SegmentFetchResult.Status.FAILED) {
            applySegmentError(okButton, dialogBinding, muxCut);
            return;
        }

        final VideoSegment[] usableSegments = result.isSuccess()
                ? SponsorBlockUtils.filterUsableSegments(result.segments)
                : new VideoSegment[0];
        final boolean usable = usableSegments.length > 0;
        final int count = usableSegments.length;
        setVideoSegments(usableSegments);

        if (muxCut) {
            final String reason = usable
                    ? getString(R.string.segments_found, count)
                    : getString(R.string.muxcut_zero_segments);

            dialogBinding.sponsorCutCheckbox.setText(
                    getString(
                            R.string.segment_cut_with_reason,
                            getString(R.string.muxcut_cut_segments),
                            reason));
            TooltipCompat.setTooltipText(
                    dialogBinding.sponsorCutCheckbox,
                    usable
                            ? getString(R.string.muxcut_found_segments, count)
                            : reason);
        } else {
            updateSponsorCutCheckbox(dialogBinding, usableSegments);

            dialogBinding.sponsorCutCheckbox.setText(
                    getString(
                            R.string.segment_cut_with_reason,
                            getString(R.string.sponsorblock_cut_segments),
                            getString(R.string.segments_found, count)));
            TooltipCompat.setTooltipText(
                    dialogBinding.sponsorCutCheckbox,
                    getString(R.string.sponsorblock_found_segments, count));
        }

        dialogBinding.sponsorCutCheckbox.setEnabled(usable);
        if (!usable) {
            dialogBinding.sponsorCutCheckbox.setChecked(false);
        }

        okButton.setEnabled(true);
        hideLoading(dialogBinding);
    }

    private void applySegmentError(
            final MenuItem okButton,
            final DownloadDialogBinding dialogBinding,
            final boolean muxCut
    ) {
        stopSegmentFetching();

        final String label = muxCut
                ? getString(R.string.muxcut_cut_segments)
                + "\n"
                + getString(R.string.muxcut_service_starting)
                : getString(R.string.sponsorblock_cut_segments)
                + "\n"
                + getString(R.string.sponsorblock_fetching_segments);

        dialogBinding.sponsorCutCheckbox.setText(label);
        dialogBinding.sponsorCutCheckbox.setEnabled(false);
        dialogBinding.sponsorCutCheckbox.setChecked(false);

        okButton.setEnabled(true);
        hideLoading(dialogBinding);
    }

    protected VideoSegment[] braveGetCutSegments() {
        return segments;
    }

    private void updateSponsorCutCheckbox(final DownloadDialogBinding dialogBinding,
                                          final VideoSegment[] videoSegments) {
        final boolean usable = videoSegments != null && videoSegments.length > 0;

        dialogBinding.sponsorCutCheckbox.setVisibility(View.VISIBLE);
        dialogBinding.sponsorCutCheckbox.setEnabled(usable);
        if (!usable) {
            dialogBinding.sponsorCutCheckbox.setChecked(false);
        }
    }

    private void setVideoSegments(final VideoSegment[] seg) {
        this.segments = seg;
    }

    private void showLoading(final DownloadDialogBinding dialogBinding) {
        dialogBinding.fileName.setVisibility(View.GONE);
        animate(dialogBinding.loadingProgressBar, true, 400);
    }

    private void hideLoading(final DownloadDialogBinding dialogBinding) {
        animate(dialogBinding.loadingProgressBar, false, 0);
        dialogBinding.fileName.setVisibility(View.VISIBLE);
    }

    protected void braveDownloadStartMissionWrapper(
            final Context context,
            final String[] urls,
            final StoredFileHelper storage,
            final char kind,
            final int threads,
            final StreamInfo streamInfo,
            final String psName,
            final String[] psArgs,
            final long nearLength,
            final ArrayList<MissionRecoveryInfo> recoveryInfo) {
        DownloadManagerService.startMission(context, urls, storage, kind, threads,
                streamInfo, psName, psArgs, nearLength, new ArrayList<>(recoveryInfo),
                this.segments);
    }
}
