package com.foobnix.pdf.info.view;

import android.app.Activity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.foobnix.android.utils.Dips;
import com.foobnix.android.utils.LOG;
import com.foobnix.pdf.info.ExtUtils;
import com.foobnix.pdf.info.R;
import com.foobnix.pdf.info.wrapper.DocumentController;

import org.ebookdroid.core.Page;
import org.ebookdroid.core.codec.CodecDocument;
import org.ebookdroid.core.codec.CodecPageInfo;
import org.ebookdroid.core.models.DocumentModel;
import org.ebookdroid.ui.viewer.VerticalViewActivity;
import org.ebookdroid.ui.viewer.ViewerActivityController;

import java.io.File;

/**
 * Dynamically adapts the reader's top header ({@code @id/editorialReaderHeader}) and bottom
 * audio dock ({@code @id/ttsActive} / {@code @id/ttsHybridRoot}) to hug the top and bottom
 * edges of the book page without dead empty bands or overlapping/clipping page text.
 */
public final class ReaderPageFrameHelper {

    private static final int TAG_APPLIED_EXTRA_TOP = R.id.editorialHeaderRow;
    private static final int TAG_APPLIED_EXTRA_BOT = R.id.ttsHybridRoot;

    private ReaderPageFrameHelper() {
    }

    /**
     * Schedules or immediately applies dynamic top/bottom panel sizing for the active reader.
     */
    public static void syncReaderFrame(final Activity activity, final DocumentController dc) {
        if (activity == null || activity.isFinishing()) {
            return;
        }
        final View parentParent = activity.findViewById(R.id.parentParent);
        if (parentParent == null) {
            return;
        }
        if (parentParent.getWidth() <= 0 || parentParent.getHeight() <= 0) {
            parentParent.post(new Runnable() {
                @Override
                public void run() {
                    applySyncNow(activity, dc);
                }
            });
            return;
        }
        applySyncNow(activity, dc);
    }

    private static void applySyncNow(final Activity activity, final DocumentController dc) {
        if (activity == null || activity.isFinishing()) {
            return;
        }
        final View parentParent = activity.findViewById(R.id.parentParent);
        if (parentParent == null) {
            return;
        }
        final int parentW = parentParent.getWidth();
        final int parentH = parentParent.getHeight();
        if (parentW <= 0 || parentH <= 0) {
            return;
        }

        final View editorialHeader = activity.findViewById(R.id.editorialReaderHeader);
        final View headerRow = activity.findViewById(R.id.editorialHeaderRow);
        final View topContainer = findTopContainer(activity, editorialHeader);

        final View ttsActive = activity.findViewById(R.id.ttsActive);
        final View ttsHybridRoot = ttsActive != null ? ttsActive.findViewById(R.id.ttsHybridRoot) : null;

        final boolean topVisible = editorialHeader != null
                && editorialHeader.getVisibility() == View.VISIBLE
                && (topContainer == null || topContainer.getVisibility() == View.VISIBLE);
        final boolean botVisible = ttsActive != null
                && ttsActive.getVisibility() == View.VISIBLE
                && ttsHybridRoot != null
                && ttsHybridRoot.getVisibility() == View.VISIBLE;

        final int prevExtraTop = getIntTag(headerRow, TAG_APPLIED_EXTRA_TOP);
        final int prevExtraBot = getIntTag(ttsHybridRoot, TAG_APPLIED_EXTRA_BOT);

        int minTopH = 0;
        if (topVisible) {
            int measuredTop = measureBaseHeight(topContainer != null ? topContainer : editorialHeader, parentW);
            minTopH = Math.max(Dips.dpToPx(53), measuredTop - prevExtraTop);
        }

        int minBotH = 0;
        if (botVisible) {
            int measuredBot = measureBaseHeight(ttsActive, parentW);
            minBotH = Math.max(Dips.dpToPx(136), measuredBot - prevExtraBot);
        }

        int targetExtraTop = 0;
        int targetExtraBot = 0;

        float aspect = resolveFixedPageAspectRatio(activity, dc);
        int[] extras = computeDynamicPanelExtras(
                parentW, parentH, minTopH, minBotH, topVisible, botVisible, aspect);
        targetExtraTop = extras[0];
        targetExtraBot = extras[1];

        boolean changed = false;
        if (headerRow != null && Math.abs(targetExtraTop - prevExtraTop) > 1) {
            int padTop = targetExtraTop / 2;
            int padBottom = targetExtraTop - padTop;
            headerRow.setPadding(
                    headerRow.getPaddingLeft(),
                    padTop,
                    headerRow.getPaddingRight(),
                    padBottom);
            headerRow.setTag(TAG_APPLIED_EXTRA_TOP, Integer.valueOf(targetExtraTop));
            changed = true;
        }

        if (ttsHybridRoot != null && Math.abs(targetExtraBot - prevExtraBot) > 1) {
            int basePadTop = Dips.dpToPx(8);
            int basePadBot = Dips.dpToPx(10);
            int extraTopHalf = targetExtraBot / 2;
            int extraBotHalf = targetExtraBot - extraTopHalf;
            ttsHybridRoot.setPadding(
                    ttsHybridRoot.getPaddingLeft(),
                    basePadTop + extraTopHalf,
                    ttsHybridRoot.getPaddingRight(),
                    basePadBot + extraBotHalf);
            ttsHybridRoot.setTag(TAG_APPLIED_EXTRA_BOT, Integer.valueOf(targetExtraBot));
            changed = true;
        }

        if (changed) {
            parentParent.requestLayout();
            LOG.d("ReaderPageFrameHelper", "Synced dynamic bars extraTop=", targetExtraTop,
                    "extraBot=", targetExtraBot, "parent=", parentW, "x", parentH);
        }

        // Keep FloatingPageNotesCard (Live Talk / Notes) anchored cleanly above dynamic bottom dock
        syncFloatingNotesCardMargin(activity, ttsActive, minBotH + targetExtraBot, botVisible);
    }

    /**
     * Computes the recommended bottom margin for {@link EditorialReaderSheets.FloatingPageNotesCard}
     * so it always sits 8dp above the live dynamic bottom audio dock.
     */
    public static int computeFloatingCardBottomMargin(Activity activity) {
        if (activity == null) {
            return Dips.dpToPx(164);
        }
        View ttsActive = activity.findViewById(R.id.ttsActive);
        View parentParent = activity.findViewById(R.id.parentParent);
        int navInset = 0;
        if (parentParent != null && parentParent.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
            navInset = Math.max(0, ((ViewGroup.MarginLayoutParams) parentParent.getLayoutParams()).bottomMargin);
        }
        if (ttsActive != null && ttsActive.getVisibility() == View.VISIBLE && ttsActive.getHeight() > 0) {
            return ttsActive.getHeight() + navInset + Dips.dpToPx(8);
        }
        return Dips.dpToPx(164) + navInset;
    }

    private static void syncFloatingNotesCardMargin(final Activity activity,
                                                    final View ttsActive,
                                                    final int expectedDockH,
                                                    final boolean botVisible) {
        final View contentView = activity.findViewById(android.R.id.content);
        if (!(contentView instanceof ViewGroup)) {
            return;
        }
        View card = contentView.findViewById(R.id.editorialNotesOverlayCard);
        if (card == null || !(card.getLayoutParams() instanceof FrameLayout.LayoutParams)) {
            return;
        }
        View parentParent = activity.findViewById(R.id.parentParent);
        int navInset = 0;
        if (parentParent != null && parentParent.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
            navInset = Math.max(0, ((ViewGroup.MarginLayoutParams) parentParent.getLayoutParams()).bottomMargin);
        }
        int dockH = botVisible
                ? (expectedDockH > 0 ? expectedDockH : (ttsActive != null ? ttsActive.getHeight() : Dips.dpToPx(156)))
                : Dips.dpToPx(16);
        int targetBottomMargin = dockH + navInset + Dips.dpToPx(8);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
        if (Math.abs(lp.bottomMargin - targetBottomMargin) > Dips.dpToPx(2)) {
            lp.bottomMargin = targetBottomMargin;
            card.setLayoutParams(lp);
        }
    }

    /**
     * Pure geometric calculation for dynamic top & bottom panel expansion so that the viewport
     * height between the panels equals {@code round(parentW / fixedPageAspectRatio)} whenever a
     * fixed-layout page fits vertically inside the available screen space.
     *
     * @return {@code int[]{extraTopPx, extraBotPx}}
     */
    public static int[] computeDynamicPanelExtras(int parentW,
                                                  int parentH,
                                                  int minTopH,
                                                  int minBotH,
                                                  boolean topVisible,
                                                  boolean botVisible,
                                                  float fixedPageAspectRatio) {
        if (parentW <= 0 || parentH <= 0) {
            return new int[]{0, 0};
        }
        if (fixedPageAspectRatio <= 0.05f || fixedPageAspectRatio >= 20.0f) {
            return new int[]{0, 0};
        }
        int renderedPageH = Math.round((float) parentW / fixedPageAspectRatio);
        int maxViewportH = parentH - (topVisible ? Math.max(0, minTopH) : 0) - (botVisible ? Math.max(0, minBotH) : 0);
        if (renderedPageH <= 120 || renderedPageH >= maxViewportH) {
            return new int[]{0, 0};
        }
        int slack = maxViewportH - renderedPageH;
        if (topVisible && botVisible) {
            int extraTop = slack / 2;
            int extraBot = slack - extraTop;
            return new int[]{extraTop, extraBot};
        } else if (topVisible) {
            return new int[]{Math.min(slack, Math.max(120, parentH / 8)), 0};
        } else if (botVisible) {
            return new int[]{0, Math.min(slack, Math.max(120, parentH / 8))};
        }
        return new int[]{0, 0};
    }

    /**
     * Returns width/height aspect ratio for fixed-layout documents (PDF, DJVU, CBZ, etc.),
     * or {@code <= 0f} for reflowable text formats (EPUB, TXT, FB2, MOBI) which natively
     * paginate to fill the viewport height between compact bars.
     */
    private static float resolveFixedPageAspectRatio(Activity activity, DocumentController dc) {
        try {
            File currentBook = dc != null ? dc.getCurrentBook() : null;
            String path = currentBook != null ? currentBook.getPath()
                    : (activity.getIntent() != null && activity.getIntent().getData() != null
                            ? activity.getIntent().getData().getPath() : null);
            if (path == null || ExtUtils.isTextFomat(path)) {
                return 0f;
            }
            if (dc != null && dc.isTextFormat()) {
                return 0f;
            }

            if (activity instanceof VerticalViewActivity) {
                ViewerActivityController vac = ((VerticalViewActivity) activity).getController();
                DocumentModel dm = vac != null ? vac.getDocumentModel() : null;
                if (dm != null) {
                    Page page = dm.getCurrentPageObject();
                    if (page == null) {
                        page = dm.getPageObject(0);
                    }
                    if (page != null) {
                        float ar = page.getAspectRatio();
                        if (ar > 0.05f) {
                            return ar;
                        }
                    }
                }
            }

            if (dc != null) {
                CodecDocument doc = dc.getCodecDocument();
                if (doc != null) {
                    int idx = Math.max(0, dc.getCurentPageFirst1() - 1);
                    CodecPageInfo cpi = doc.getPageInfo(idx);
                    if (cpi != null && cpi.width > 0 && cpi.height > 0) {
                        boolean rot90 = (cpi.rotation % 180) != 0;
                        float w = rot90 ? cpi.height : cpi.width;
                        float h = rot90 ? cpi.width : cpi.height;
                        return w / h;
                    }
                }
            }
        } catch (Throwable t) {
            LOG.d("ReaderPageFrameHelper", "resolveFixedPageAspectRatio fallback", t.getMessage());
        }
        return 0f;
    }

    private static View findTopContainer(Activity activity, View editorialHeader) {
        View v = activity.findViewById(R.id.document_title_bar);
        if (v != null) {
            return v;
        }
        v = activity.findViewById(R.id.actionBar);
        if (v != null) {
            return v;
        }
        return editorialHeader;
    }

    private static int measureBaseHeight(View view, int parentW) {
        if (view == null) {
            return 0;
        }
        if (view.getHeight() > 0) {
            return view.getHeight();
        }
        int wSpec = View.MeasureSpec.makeMeasureSpec(parentW, View.MeasureSpec.EXACTLY);
        int hSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        view.measure(wSpec, hSpec);
        return view.getMeasuredHeight();
    }

    private static int getIntTag(View v, int key) {
        if (v == null) {
            return 0;
        }
        Object tag = v.getTag(key);
        return tag instanceof Integer ? ((Integer) tag).intValue() : 0;
    }
}
