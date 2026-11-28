package com.foobnix.tts;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.widget.SwitchCompat;

import com.foobnix.android.utils.Dips;
import com.foobnix.android.utils.Keyboards;
import com.foobnix.android.utils.TxtUtils;
import com.foobnix.model.AppState;
import com.foobnix.pdf.info.R;
import com.foobnix.pdf.info.TintUtil;
import com.foobnix.pdf.info.wrapper.DocumentController;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pixel-faithful ElevenLabs Reader "Select a voice" full-screen sheet (References 09-10-49, 09-10-53, 09-10-57, 09-11-00):
 * - Explore View: "Select a voice" + Search icon + X, [Explore | Recents | Favorites],
 *   "Trending voices" + "See all ->", 4 voice rows with gradient orbs + heart toggle,
 *   "Design your own narrator" (+) studio card, "Voice Collections" pastel cards,
 *   and sticky [Reset] + [Save] footer.
 * - Dedicated Search View (09-10-57): [<-] [Search library voices] [Sliders].
 * - Dedicated Filters View (09-11-00): [X] "Filters" + Sort by / Language / Accent / Age / Gender + [Reset] [Apply].
 */
public final class VoiceSelectorDialog {

    private static final int TAB_EXPLORE = 0;
    private static final int TAB_RECENTS = 1;
    private static final int TAB_FAVORITES = 2;

    private VoiceSelectorDialog() {
    }

    public static String getActivePersonaLabel(Context c) {
        if (!AppState.get().ttsUseEdgeAi) {
            return c.getString(R.string.tts_engine_google_local);
        }
        String voiceLabel = formatShortVoiceName(AppState.get().ttsEdgeVoice, c);
        if (AppState.get().ttsUseGemma && TxtUtils.isNotEmpty(AppState.get().ttsGemmaPrompt)) {
            String p = AppState.get().ttsGemmaPrompt.trim();
            String lower = p.toLowerCase(Locale.ROOT);
            String persona;
            if (lower.contains("einstein") || lower.contains("эйнштейн")) {
                persona = c.getString(R.string.tts_gemma_preset_einstein);
            } else if (lower.contains("physic") || lower.contains("физик")) {
                persona = c.getString(R.string.tts_gemma_preset_physics);
            } else if (lower.contains("story") || lower.contains("audiobook") || lower.contains("рассказ") || lower.contains("диктор")) {
                persona = c.getString(R.string.tts_gemma_preset_storyteller);
            } else {
                persona = p.length() > 16 ? p.substring(0, 16).trim() + "…" : p;
            }
            return persona + " · " + voiceLabel;
        }
        return voiceLabel;
    }

    public static String getActiveAvatarInitials(Context c) {
        if (!AppState.get().ttsUseEdgeAi) {
            return "TTS";
        }
        if (AppState.get().ttsUseGemma && TxtUtils.isNotEmpty(AppState.get().ttsGemmaPrompt)) {
            String lower = AppState.get().ttsGemmaPrompt.toLowerCase(Locale.ROOT);
            if (lower.contains("einstein") || lower.contains("эйнштейн")) {
                return "AE";
            }
            if (lower.contains("physic") || lower.contains("физик")) {
                return "Φ";
            }
            if (lower.contains("story") || lower.contains("рассказ")) {
                return "📖";
            }
            return "AI";
        }
        String v = AppState.get().ttsEdgeVoice;
        if (TxtUtils.isEmpty(v)) {
            return "AI";
        }
        String clean = formatShortVoiceName(v, c);
        return clean.length() >= 2 ? clean.substring(0, 2).toUpperCase(Locale.ROOT) : "AI";
    }

    public static String formatShortVoiceName(String shortName, Context c) {
        if (TxtUtils.isEmpty(shortName)) {
            return "Burt Reynolds";
        }
        String s = shortName.trim();
        int lastDash = s.lastIndexOf('-');
        if (lastDash > 0 && lastDash + 1 < s.length()) {
            s = s.substring(lastDash + 1);
        }
        s = s.replace("MultilingualNeural", " Multilingual")
             .replace("Neural", "");
        return s.trim();
    }

    private static Set<String> parseCsvSet(String csv) {
        Set<String> set = new LinkedHashSet<String>();
        if (TxtUtils.isNotEmpty(csv)) {
            for (String item : csv.split(",")) {
                if (TxtUtils.isNotEmpty(item)) {
                    set.add(item.trim());
                }
            }
        }
        return set;
    }

    private static String joinCsvSet(Set<String> set) {
        StringBuilder sb = new StringBuilder();
        for (String s : set) {
            if (sb.length() > 0) sb.append(',');
            sb.append(s);
        }
        return sb.toString();
    }

    public static void show(final Activity activity,
                            final DocumentController dc,
                            final Runnable onSaved) {
        if (activity == null || activity.isFinishing()) {
            return;
        }

        final int bgWhite = Color.WHITE;
        final int inkPrimary = Color.parseColor("#141416");
        final int inkSecondary = Color.parseColor("#6E6E77");
        final int pillLight = Color.parseColor("#F3F4F6");
        final int pillBorder = Color.parseColor("#E5E7EB");

        final String[] selectedVoice = new String[]{AppState.get().ttsEdgeVoice == null ? "" : AppState.get().ttsEdgeVoice};
        final boolean[] useEdge = new boolean[]{AppState.get().ttsUseEdgeAi};
        final boolean[] useGemma = new boolean[]{AppState.get().ttsUseGemma};
        final String[] gemmaPrompt = new String[]{AppState.get().ttsGemmaPrompt == null ? "" : AppState.get().ttsGemmaPrompt};

        final int[] activeTab = new int[]{TAB_EXPLORE};
        final boolean[] showAllTrending = new boolean[]{false};
        final String[] searchQuery = new String[]{""};
        final String[] filterGender = new String[]{"Any"};
        final String[] filterLang = new String[]{"Any"};
        final String[] filterAccent = new String[]{"Any"};
        final String[] filterAge = new String[]{"Any"};
        final String[] filterSort = new String[]{"Most Users"};

        final Set<String> favSet = parseCsvSet(AppState.get().ttsVoiceFavorites);
        final Set<String> recentSet = parseCsvSet(AppState.get().ttsVoiceRecents);

        final List<EdgeTtsClient.EdgeVoice> allVoices = new ArrayList<EdgeTtsClient.EdgeVoice>();
        final EdgeTtsClient.EdgeVoice autoEntry = new EdgeTtsClient.EdgeVoice(
                "", "en-US", "Male", "Burt Reynolds™ — Iconic, Crisp & Resonant");
        allVoices.add(autoEntry);
        allVoices.addAll(EdgeTtsClient.builtInFallbackVoices());

        final Dialog dialog = new Dialog(activity, android.R.style.Theme_Light_NoTitleBar);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        final FrameLayout deckRoot = new FrameLayout(activity);
        deckRoot.setBackgroundColor(bgWhite);

        // =========================================================================
        // DECK 1: MAIN "SELECT A VOICE" VIEW (References 09-10-49 & 09-10-53)
        // =========================================================================
        final LinearLayout explorePage = new LinearLayout(activity);
        explorePage.setOrientation(LinearLayout.VERTICAL);
        explorePage.setBackgroundColor(bgWhite);
        explorePage.setPadding(0, Dips.dpToPx(14), 0, 0);

        // Header: "Select a voice" + Search Icon Circle + Close X Circle
        LinearLayout headerRow = new LinearLayout(activity);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        headerRow.setPadding(Dips.dpToPx(20), Dips.dpToPx(6), Dips.dpToPx(16), Dips.dpToPx(10));

        TextView titleView = new TextView(activity);
        titleView.setText(R.string.ai_select_voice_title);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setTextSize(22);
        titleView.setTextColor(inkPrimary);
        headerRow.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageView openSearchBtn = createCircleButton(activity, R.drawable.glyphicons_28_search, pillLight, inkPrimary);
        openSearchBtn.setContentDescription("Search voices");
        LinearLayout.LayoutParams sBtnLp = new LinearLayout.LayoutParams(Dips.dpToPx(38), Dips.dpToPx(38));
        sBtnLp.rightMargin = Dips.dpToPx(10);
        headerRow.addView(openSearchBtn, sBtnLp);

        ImageView closeBtn = createCircleButton(activity, R.drawable.ic_editorial_close, pillLight, inkPrimary);
        closeBtn.setContentDescription("Close voices");
        closeBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                dialog.dismiss();
            }
        });
        headerRow.addView(closeBtn, new LinearLayout.LayoutParams(Dips.dpToPx(38), Dips.dpToPx(38)));
        explorePage.addView(headerRow);

        // Category Chips: Explore | Recents | Favorites
        LinearLayout tabRow = new LinearLayout(activity);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        tabRow.setPadding(Dips.dpToPx(20), Dips.dpToPx(4), Dips.dpToPx(20), Dips.dpToPx(12));
        final TextView chipExplore = createPillTab(activity, activity.getString(R.string.ai_filter_all));
        final TextView chipRecents = createPillTab(activity, activity.getString(R.string.ai_filter_recents));
        final TextView chipFavorites = createPillTab(activity, activity.getString(R.string.ai_filter_favorites));
        final TextView[] mainTabs = new TextView[]{chipExplore, chipRecents, chipFavorites};
        for (TextView t : mainTabs) {
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Dips.dpToPx(36));
            tlp.rightMargin = Dips.dpToPx(8);
            tabRow.addView(t, tlp);
        }
        explorePage.addView(tabRow);

        // Scrollable body
        ScrollView exploreScroll = new ScrollView(activity);
        exploreScroll.setVerticalScrollBarEnabled(false);
        LinearLayout bodyCol = new LinearLayout(activity);
        bodyCol.setOrientation(LinearLayout.VERTICAL);
        bodyCol.setPadding(Dips.dpToPx(20), Dips.dpToPx(4), Dips.dpToPx(20), Dips.dpToPx(24));

        // Trending voices section header + "See all ->"
        LinearLayout trendingHeader = new LinearLayout(activity);
        trendingHeader.setOrientation(LinearLayout.HORIZONTAL);
        trendingHeader.setGravity(Gravity.CENTER_VERTICAL);
        trendingHeader.setPadding(0, Dips.dpToPx(4), 0, Dips.dpToPx(10));

        TextView trendingTitle = new TextView(activity);
        trendingTitle.setText(R.string.ai_trending_voices_title);
        trendingTitle.setTypeface(Typeface.DEFAULT_BOLD);
        trendingTitle.setTextSize(17);
        trendingTitle.setTextColor(inkPrimary);
        trendingHeader.addView(trendingTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView seeAllBtn = new TextView(activity);
        seeAllBtn.setText("See all →");
        seeAllBtn.setTextSize(13.5f);
        seeAllBtn.setTextColor(inkSecondary);
        trendingHeader.addView(seeAllBtn);
        bodyCol.addView(trendingHeader);

        final LinearLayout trendingVoicesContainer = new LinearLayout(activity);
        trendingVoicesContainer.setOrientation(LinearLayout.VERTICAL);
        bodyCol.addView(trendingVoicesContainer);

        // "Design your own narrator" card (09-10-49 / 09-10-53)
        LinearLayout narratorCard = new LinearLayout(activity);
        narratorCard.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable nCardBg = new GradientDrawable();
        nCardBg.setColor(Color.parseColor("#FAFAFC"));
        nCardBg.setCornerRadius(Dips.dpToPx(18));
        nCardBg.setStroke(Dips.dpToPx(1), pillBorder);
        narratorCard.setBackground(nCardBg);
        narratorCard.setPadding(Dips.dpToPx(16), Dips.dpToPx(16), Dips.dpToPx(16), Dips.dpToPx(16));
        LinearLayout.LayoutParams nCardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nCardLp.topMargin = Dips.dpToPx(18);
        nCardLp.bottomMargin = Dips.dpToPx(22);

        LinearLayout narratorRow = new LinearLayout(activity);
        narratorRow.setOrientation(LinearLayout.HORIZONTAL);
        narratorRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView plusCircle = new TextView(activity);
        plusCircle.setText("+");
        plusCircle.setTextSize(22);
        plusCircle.setTextColor(inkPrimary);
        plusCircle.setGravity(Gravity.CENTER);
        GradientDrawable plusBg = new GradientDrawable();
        plusBg.setShape(GradientDrawable.OVAL);
        plusBg.setColor(pillLight);
        plusCircle.setBackground(plusBg);
        LinearLayout.LayoutParams plusLp = new LinearLayout.LayoutParams(Dips.dpToPx(44), Dips.dpToPx(44));
        plusLp.rightMargin = Dips.dpToPx(14);
        narratorRow.addView(plusCircle, plusLp);

        LinearLayout narratorTextCol = new LinearLayout(activity);
        narratorTextCol.setOrientation(LinearLayout.VERTICAL);
        TextView nTitle = new TextView(activity);
        nTitle.setText(R.string.ai_design_narrator_title);
        nTitle.setTypeface(Typeface.DEFAULT_BOLD);
        nTitle.setTextSize(15.5f);
        nTitle.setTextColor(inkPrimary);
        TextView nSub = new TextView(activity);
        nSub.setText(R.string.ai_design_narrator_subtitle);
        nSub.setTextSize(12.5f);
        nSub.setTextColor(inkSecondary);
        narratorTextCol.addView(nTitle);
        narratorTextCol.addView(nSub);
        narratorRow.addView(narratorTextCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        narratorCard.addView(narratorRow);

        // Expandable Gemma Persona Studio inside Design Your Own Narrator
        final LinearLayout gemmaStudio = new LinearLayout(activity);
        gemmaStudio.setOrientation(LinearLayout.VERTICAL);
        gemmaStudio.setVisibility(View.GONE);
        gemmaStudio.setPadding(0, Dips.dpToPx(12), 0, 0);

        LinearLayout gemmaEnableRow = new LinearLayout(activity);
        gemmaEnableRow.setOrientation(LinearLayout.HORIZONTAL);
        gemmaEnableRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView gemmaEnableLbl = new TextView(activity);
        gemmaEnableLbl.setText(R.string.tts_gemma_page_ai_title);
        gemmaEnableLbl.setTextColor(inkPrimary);
        gemmaEnableLbl.setTextSize(13.5f);
        gemmaEnableRow.addView(gemmaEnableLbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final SwitchCompat gemmaSwitch = new SwitchCompat(activity);
        gemmaSwitch.setChecked(useGemma[0]);
        gemmaEnableRow.addView(gemmaSwitch);
        gemmaStudio.addView(gemmaEnableRow);

        HorizontalScrollView presetScroll = new HorizontalScrollView(activity);
        presetScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout presetRow = new LinearLayout(activity);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        presetRow.setPadding(0, Dips.dpToPx(8), 0, Dips.dpToPx(8));

        final EditText promptInput = new EditText(activity);
        promptInput.setText(gemmaPrompt[0]);
        promptInput.setHint(R.string.tts_gemma_prompt_hint);
        promptInput.setTextSize(13f);
        promptInput.setTextColor(inkPrimary);
        promptInput.setHintTextColor(inkSecondary);
        promptInput.setMinLines(2);
        promptInput.setMaxLines(4);
        GradientDrawable pInBg = new GradientDrawable();
        pInBg.setColor(Color.WHITE);
        pInBg.setCornerRadius(Dips.dpToPx(12));
        pInBg.setStroke(Dips.dpToPx(1), pillBorder);
        promptInput.setBackground(pInBg);
        promptInput.setPadding(Dips.dpToPx(12), Dips.dpToPx(8), Dips.dpToPx(12), Dips.dpToPx(8));

        final TextView dspBadge = new TextView(activity);
        dspBadge.setTextSize(11.5f);
        dspBadge.setTypeface(Typeface.DEFAULT_BOLD);
        dspBadge.setTextColor(Color.parseColor("#9F1239"));
        GradientDrawable dspBg = new GradientDrawable();
        dspBg.setColor(Color.parseColor("#FFF1F2"));
        dspBg.setCornerRadius(Dips.dpToPx(10));
        dspBg.setStroke(Dips.dpToPx(1), Color.parseColor("#FECDD3"));
        dspBadge.setBackground(dspBg);
        dspBadge.setPadding(Dips.dpToPx(10), Dips.dpToPx(6), Dips.dpToPx(10), Dips.dpToPx(6));
        LinearLayout.LayoutParams dspLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dspLp.topMargin = Dips.dpToPx(8);

        final Runnable updateDspBadge = new Runnable() {
            @Override public void run() {
                String p = gemmaPrompt[0] == null ? "" : gemmaPrompt[0].trim();
                if (!useGemma[0] || p.isEmpty()) {
                    dspBadge.setVisibility(View.GONE);
                    return;
                }
                VoiceFilterEngine.Params inferred = VoiceFilterEngine.Params.inferFromPrompt(p);
                dspBadge.setVisibility(View.VISIBLE);
                if (!inferred.isNeutral()) {
                    String label = inferred.presetLabel.isEmpty() ? "Custom Character" : inferred.presetLabel;
                    dspBadge.setText(String.format(Locale.US,
                            "✦ Neural SSML + Vocal-Tract: %s (F0 %+.1fst · tract %.2fx · warmth %+.1fdB)",
                            label, inferred.pitchSemitones(), inferred.formantScale, inferred.bassDb));
                } else {
                    dspBadge.setText("✦ Neural SSML + TD-PSOLA Vocal-Tract: Gemma 4 tunes F0 & tract resonance");
                }
            }
        };

        promptInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                gemmaPrompt[0] = s == null ? "" : s.toString();
                updateDspBadge.run();
            }
        });

        String[][] presets = new String[][]{
                {activity.getString(R.string.tts_gemma_preset_default), ""},
                {activity.getString(R.string.tts_gemma_preset_physics), activity.getString(R.string.tts_gemma_preset_physics_prompt)},
                {activity.getString(R.string.tts_gemma_preset_einstein), activity.getString(R.string.tts_gemma_preset_einstein_prompt)},
                {activity.getString(R.string.tts_gemma_preset_storyteller), activity.getString(R.string.tts_gemma_preset_storyteller_prompt)}
        };
        for (final String[] pr : presets) {
            TextView pChip = createPillTab(activity, pr[0]);
            GradientDrawable cpBg = new GradientDrawable();
            cpBg.setColor(pillLight);
            cpBg.setCornerRadius(Dips.dpToPx(16));
            pChip.setBackground(cpBg);
            pChip.setTextColor(inkPrimary);
            pChip.setTextSize(12.5f);
            pChip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    useGemma[0] = true;
                    gemmaSwitch.setChecked(true);
                    promptInput.setText(pr[1]);
                    gemmaPrompt[0] = pr[1];
                    updateDspBadge.run();
                }
            });
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Dips.dpToPx(32));
            plp.rightMargin = Dips.dpToPx(6);
            presetRow.addView(pChip, plp);
        }
        presetScroll.addView(presetRow);
        gemmaStudio.addView(presetScroll);
        gemmaStudio.addView(promptInput);
        gemmaStudio.addView(dspBadge, dspLp);

        gemmaSwitch.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                useGemma[0] = checked;
                updateDspBadge.run();
            }
        });
        updateDspBadge.run();
        narratorRow.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean open = gemmaStudio.getVisibility() != View.VISIBLE;
                gemmaStudio.setVisibility(open ? View.VISIBLE : View.GONE);
            }
        });
        narratorCard.addView(gemmaStudio);
        bodyCol.addView(narratorCard, nCardLp);

        // "Voice Collections" section (Screenshot 09-10-53)
        TextView collectionsTitle = new TextView(activity);
        collectionsTitle.setText(R.string.ai_voice_collections_title);
        collectionsTitle.setTypeface(Typeface.DEFAULT_BOLD);
        collectionsTitle.setTextSize(17);
        collectionsTitle.setTextColor(inkPrimary);
        collectionsTitle.setPadding(0, 0, 0, Dips.dpToPx(12));
        bodyCol.addView(collectionsTitle);

        String[][] collections = new String[][]{
                {"Iconic Voices", "#EDE9FE", "#6D28D9", "en"},
                {"Best Voices for Stories", "#DCFCE7", "#15803D", "Female"},
                {"Best for Non-Fiction", "#E0F2FE", "#0369A1", "Male"},
                {"Expressive Character Voices", "#FFE4E6", "#BE123C", "Multilingual"},
                {"Calming Voices for Wellness", "#FEF3C7", "#B45309", "Female"}
        };
        for (final String[] col : collections) {
            LinearLayout cCard = new LinearLayout(activity);
            cCard.setOrientation(LinearLayout.HORIZONTAL);
            cCard.setGravity(Gravity.CENTER_VERTICAL);
            GradientDrawable cBg = new GradientDrawable();
            cBg.setColor(Color.parseColor(col[1]));
            cBg.setCornerRadius(Dips.dpToPx(18));
            cCard.setBackground(cBg);
            cCard.setPadding(Dips.dpToPx(18), Dips.dpToPx(18), Dips.dpToPx(18), Dips.dpToPx(18));
            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Dips.dpToPx(76));
            cLp.bottomMargin = Dips.dpToPx(12);

            TextView cLabel = new TextView(activity);
            cLabel.setText(col[0]);
            cLabel.setTypeface(Typeface.DEFAULT_BOLD);
            cLabel.setTextSize(15.5f);
            cLabel.setTextColor(inkPrimary);
            cCard.addView(cLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            // Overlapping decorative voice orbs on right
            LinearLayout orbCluster = new LinearLayout(activity);
            orbCluster.setOrientation(LinearLayout.HORIZONTAL);
            int[] orbColors = new int[]{Color.parseColor(col[2]), TintUtil.color, Color.parseColor("#3B82F6")};
            for (int oc : orbColors) {
                View miniOrb = new View(activity);
                GradientDrawable moBg = new GradientDrawable(
                        GradientDrawable.Orientation.TL_BR, new int[]{oc, Color.WHITE});
                moBg.setShape(GradientDrawable.OVAL);
                moBg.setStroke(Dips.dpToPx(2), Color.WHITE);
                miniOrb.setBackground(moBg);
                LinearLayout.LayoutParams moLp = new LinearLayout.LayoutParams(Dips.dpToPx(28), Dips.dpToPx(28));
                moLp.leftMargin = -Dips.dpToPx(6);
                orbCluster.addView(miniOrb, moLp);
            }
            cCard.addView(orbCluster);
            bodyCol.addView(cCard, cLp);
        }

        exploreScroll.addView(bodyCol);
        explorePage.addView(exploreScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Sticky Footer: [Reset] (light pill) + [Save] (dark pill) (09-10-49 / 09-10-53)
        View footerDivider = new View(activity);
        footerDivider.setBackgroundColor(pillBorder);
        explorePage.addView(footerDivider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Dips.DP_1));

        LinearLayout footerRow = new LinearLayout(activity);
        footerRow.setOrientation(LinearLayout.HORIZONTAL);
        footerRow.setPadding(Dips.dpToPx(20), Dips.dpToPx(12), Dips.dpToPx(20), Dips.dpToPx(16));

        TextView resetBtn = new TextView(activity);
        resetBtn.setText(R.string.ai_reset);
        resetBtn.setGravity(Gravity.CENTER);
        resetBtn.setTypeface(Typeface.DEFAULT_BOLD);
        resetBtn.setTextSize(15);
        resetBtn.setTextColor(inkPrimary);
        GradientDrawable resetBg = new GradientDrawable();
        resetBg.setColor(pillLight);
        resetBg.setCornerRadius(Dips.dpToPx(24));
        resetBtn.setBackground(resetBg);

        TextView saveBtn = new TextView(activity);
        saveBtn.setText(R.string.ai_apply_save);
        saveBtn.setGravity(Gravity.CENTER);
        saveBtn.setTypeface(Typeface.DEFAULT_BOLD);
        saveBtn.setTextSize(15);
        saveBtn.setTextColor(Color.WHITE);
        GradientDrawable saveBg = new GradientDrawable();
        saveBg.setColor(inkPrimary);
        saveBg.setCornerRadius(Dips.dpToPx(24));
        saveBtn.setBackground(saveBg);

        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(0, Dips.dpToPx(48), 1f);
        rLp.rightMargin = Dips.dpToPx(12);
        LinearLayout.LayoutParams svLp = new LinearLayout.LayoutParams(0, Dips.dpToPx(48), 1f);
        footerRow.addView(resetBtn, rLp);
        footerRow.addView(saveBtn, svLp);
        explorePage.addView(footerRow);

        // =========================================================================
        // DECK 2: DEDICATED SEARCH VIEW (Screenshot 09-10-57)
        // =========================================================================
        final LinearLayout searchPage = new LinearLayout(activity);
        searchPage.setOrientation(LinearLayout.VERTICAL);
        searchPage.setBackgroundColor(bgWhite);
        searchPage.setVisibility(View.GONE);
        searchPage.setPadding(0, Dips.dpToPx(14), 0, 0);

        LinearLayout searchTopBar = new LinearLayout(activity);
        searchTopBar.setOrientation(LinearLayout.HORIZONTAL);
        searchTopBar.setGravity(Gravity.CENTER_VERTICAL);
        searchTopBar.setPadding(Dips.dpToPx(14), Dips.dpToPx(6), Dips.dpToPx(14), Dips.dpToPx(10));

        ImageView searchBackBtn = createCircleButton(activity, R.drawable.ic_editorial_arrow_back, Color.TRANSPARENT, inkPrimary);
        searchBackBtn.setContentDescription("Back from search");
        searchTopBar.addView(searchBackBtn, new LinearLayout.LayoutParams(Dips.dpToPx(40), Dips.dpToPx(40)));

        final EditText searchField = new EditText(activity);
        searchField.setHint(R.string.ai_search_voices_hint);
        searchField.setHintTextColor(inkSecondary);
        searchField.setTextColor(inkPrimary);
        searchField.setSingleLine(true);
        searchField.setTextSize(15);
        GradientDrawable sfBg = new GradientDrawable();
        sfBg.setColor(pillLight);
        sfBg.setCornerRadius(Dips.dpToPx(22));
        searchField.setBackground(sfBg);
        searchField.setPadding(Dips.dpToPx(16), Dips.dpToPx(10), Dips.dpToPx(16), Dips.dpToPx(10));
        LinearLayout.LayoutParams sfLp = new LinearLayout.LayoutParams(0, Dips.dpToPx(42), 1f);
        sfLp.leftMargin = Dips.dpToPx(8);
        sfLp.rightMargin = Dips.dpToPx(8);
        searchTopBar.addView(searchField, sfLp);

        ImageView openFiltersBtn = createCircleButton(activity, R.drawable.ic_editorial_sliders, pillLight, inkPrimary);
        openFiltersBtn.setContentDescription("Voice filters");
        searchTopBar.addView(openFiltersBtn, new LinearLayout.LayoutParams(Dips.dpToPx(40), Dips.dpToPx(40)));
        searchPage.addView(searchTopBar);

        ScrollView searchResultsScroll = new ScrollView(activity);
        final LinearLayout searchResultsContainer = new LinearLayout(activity);
        searchResultsContainer.setOrientation(LinearLayout.VERTICAL);
        searchResultsContainer.setPadding(Dips.dpToPx(20), Dips.dpToPx(8), Dips.dpToPx(20), Dips.dpToPx(24));
        searchResultsScroll.addView(searchResultsContainer);
        searchPage.addView(searchResultsScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // =========================================================================
        // DECK 3: DEDICATED FILTERS VIEW (Screenshot 09-11-00)
        // =========================================================================
        final LinearLayout filtersPage = new LinearLayout(activity);
        filtersPage.setOrientation(LinearLayout.VERTICAL);
        filtersPage.setBackgroundColor(bgWhite);
        filtersPage.setVisibility(View.GONE);
        filtersPage.setPadding(0, Dips.dpToPx(14), 0, 0);

        LinearLayout filtersHeader = new LinearLayout(activity);
        filtersHeader.setOrientation(LinearLayout.HORIZONTAL);
        filtersHeader.setGravity(Gravity.CENTER_VERTICAL);
        filtersHeader.setPadding(Dips.dpToPx(16), Dips.dpToPx(6), Dips.dpToPx(20), Dips.dpToPx(12));

        ImageView closeFiltersBtn = createCircleButton(activity, R.drawable.ic_editorial_close, pillLight, inkPrimary);
        closeFiltersBtn.setContentDescription("Close voice filters");
        filtersHeader.addView(closeFiltersBtn, new LinearLayout.LayoutParams(Dips.dpToPx(38), Dips.dpToPx(38)));

        TextView filtersTitle = new TextView(activity);
        filtersTitle.setText(R.string.ai_filters_title);
        filtersTitle.setTypeface(Typeface.DEFAULT_BOLD);
        filtersTitle.setTextSize(19);
        filtersTitle.setTextColor(inkPrimary);
        filtersTitle.setGravity(Gravity.CENTER);
        filtersHeader.addView(filtersTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        View spacer = new View(activity);
        filtersHeader.addView(spacer, new LinearLayout.LayoutParams(Dips.dpToPx(38), Dips.dpToPx(38)));
        filtersPage.addView(filtersHeader);

        ScrollView filtersScroll = new ScrollView(activity);
        LinearLayout filtersBody = new LinearLayout(activity);
        filtersBody.setOrientation(LinearLayout.VERTICAL);
        filtersBody.setPadding(Dips.dpToPx(20), Dips.dpToPx(8), Dips.dpToPx(20), Dips.dpToPx(24));

        // Sort by dropdown row
        addFilterDropdownSection(activity, filtersBody, "Sort by", filterSort,
                new String[]{"Most Users", "Trending", "Latest"});
        // Language dropdown row
        addFilterDropdownSection(activity, filtersBody, "Language", filterLang,
                new String[]{"Any", "en", "ru", "de", "fr", "es", "zh"});
        // Accent dropdown row
        addFilterDropdownSection(activity, filtersBody, "Accent", filterAccent,
                new String[]{"Any", "US", "GB", "AU", "IN"});
        // Age segmented pills
        addFilterPillGroup(activity, filtersBody, "Age", filterAge,
                new String[]{"Any", "Young", "Middle Aged", "Old"});
        // Gender segmented pills
        addFilterPillGroup(activity, filtersBody, "Gender", filterGender,
                new String[]{"Any", "Male", "Female", "Neutral"});

        filtersScroll.addView(filtersBody);
        filtersPage.addView(filtersScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout filtersFooter = new LinearLayout(activity);
        filtersFooter.setOrientation(LinearLayout.HORIZONTAL);
        filtersFooter.setPadding(Dips.dpToPx(20), Dips.dpToPx(12), Dips.dpToPx(20), Dips.dpToPx(16));

        TextView fResetBtn = new TextView(activity);
        fResetBtn.setText(R.string.ai_reset);
        fResetBtn.setGravity(Gravity.CENTER);
        fResetBtn.setTypeface(Typeface.DEFAULT_BOLD);
        fResetBtn.setTextSize(15);
        fResetBtn.setTextColor(inkPrimary);
        fResetBtn.setBackground(resetBg.getConstantState().newDrawable().mutate());

        TextView fApplyBtn = new TextView(activity);
        fApplyBtn.setText(R.string.ai_apply);
        fApplyBtn.setGravity(Gravity.CENTER);
        fApplyBtn.setTypeface(Typeface.DEFAULT_BOLD);
        fApplyBtn.setTextSize(15);
        fApplyBtn.setTextColor(Color.WHITE);
        fApplyBtn.setBackground(saveBg.getConstantState().newDrawable().mutate());

        filtersFooter.addView(fResetBtn, rLp);
        filtersFooter.addView(fApplyBtn, svLp);
        filtersPage.addView(filtersFooter);

        deckRoot.addView(explorePage);
        deckRoot.addView(searchPage);
        deckRoot.addView(filtersPage);

        // =========================================================================
        // RENDERING & INTERACTION WIRING
        // =========================================================================
        final int[][] orbPalettes = new int[][]{
                {Color.parseColor("#38BDF8"), Color.parseColor("#6366F1")},
                {Color.parseColor("#F472B6"), Color.parseColor("#FB923C")},
                {Color.parseColor("#34D399"), Color.parseColor("#0EA5E9")},
                {Color.parseColor("#A78BFA"), Color.parseColor("#EC4899")},
                {Color.parseColor("#FBBF24"), Color.parseColor("#EF4444")}
        };

        final Runnable[] renderAllRef = new Runnable[1];
        renderAllRef[0] = new Runnable() {
            @Override
            public void run() {
                // Style Explore / Recents / Favorites chips
                for (int i = 0; i < mainTabs.length; i++) {
                    boolean active = (i == activeTab[0]);
                    GradientDrawable bg = new GradientDrawable();
                    bg.setColor(active ? inkPrimary : pillLight);
                    bg.setCornerRadius(Dips.dpToPx(18));
                    mainTabs[i].setBackground(bg);
                    mainTabs[i].setTextColor(active ? Color.WHITE : inkPrimary);
                }

                // Populate Explore Trending list
                trendingVoicesContainer.removeAllViews();
                List<EdgeTtsClient.EdgeVoice> sourceList = new ArrayList<EdgeTtsClient.EdgeVoice>();
                for (EdgeTtsClient.EdgeVoice ev : allVoices) {
                    if (activeTab[0] == TAB_FAVORITES && !favSet.contains(ev.shortName)) {
                        continue;
                    }
                    if (activeTab[0] == TAB_RECENTS && !recentSet.contains(ev.shortName) && !ev.shortName.equals(selectedVoice[0])) {
                        continue;
                    }
                    sourceList.add(ev);
                }
                int limit = (activeTab[0] == TAB_EXPLORE && !showAllTrending[0]) ? Math.min(4, sourceList.size()) : sourceList.size();
                seeAllBtn.setText(showAllTrending[0] ? "Show less" : "See all →");
                for (int i = 0; i < limit; i++) {
                    trendingVoicesContainer.addView(buildVoiceRow(
                            activity, sourceList.get(i), selectedVoice, useEdge, favSet, recentSet, orbPalettes, renderAllRef[0]));
                }

                // Populate Search Results list
                searchResultsContainer.removeAllViews();
                String q = searchQuery[0].trim().toLowerCase(Locale.ROOT);
                for (EdgeTtsClient.EdgeVoice ev : allVoices) {
                    if (!"Any".equals(filterGender[0]) && !ev.gender.equalsIgnoreCase(filterGender[0])) {
                        continue;
                    }
                    if (!"Any".equals(filterLang[0]) && !ev.locale.toLowerCase(Locale.ROOT).startsWith(filterLang[0].toLowerCase(Locale.ROOT))) {
                        continue;
                    }
                    if (!"Any".equals(filterAccent[0]) && !ev.locale.toUpperCase(Locale.ROOT).contains(filterAccent[0])) {
                        continue;
                    }
                    if (!q.isEmpty()) {
                        String hay = (ev.shortName + " " + ev.friendlyName + " " + ev.locale + " " + ev.gender).toLowerCase(Locale.ROOT);
                        if (!hay.contains(q)) continue;
                    }
                    searchResultsContainer.addView(buildVoiceRow(
                            activity, ev, selectedVoice, useEdge, favSet, recentSet, orbPalettes, renderAllRef[0]));
                }
            }
        };

        for (int i = 0; i < mainTabs.length; i++) {
            final int idx = i;
            mainTabs[i].setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    activeTab[0] = idx;
                    renderAllRef[0].run();
                }
            });
        }

        seeAllBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showAllTrending[0] = !showAllTrending[0];
                renderAllRef[0].run();
            }
        });

        openSearchBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                explorePage.setVisibility(View.GONE);
                filtersPage.setVisibility(View.GONE);
                searchPage.setVisibility(View.VISIBLE);
                searchField.requestFocus();
                renderAllRef[0].run();
            }
        });

        searchBackBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Keyboards.close(searchField);
                searchPage.setVisibility(View.GONE);
                explorePage.setVisibility(View.VISIBLE);
            }
        });

        openFiltersBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Keyboards.close(searchField);
                searchPage.setVisibility(View.GONE);
                filtersPage.setVisibility(View.VISIBLE);
            }
        });

        closeFiltersBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                filtersPage.setVisibility(View.GONE);
                searchPage.setVisibility(View.VISIBLE);
                renderAllRef[0].run();
            }
        });

        fResetBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                filterGender[0] = "Any";
                filterLang[0] = "Any";
                filterAccent[0] = "Any";
                filterAge[0] = "Any";
                filterSort[0] = "Most Users";
                filtersPage.setVisibility(View.GONE);
                searchPage.setVisibility(View.VISIBLE);
                renderAllRef[0].run();
            }
        });

        fApplyBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                filtersPage.setVisibility(View.GONE);
                searchPage.setVisibility(View.VISIBLE);
                renderAllRef[0].run();
            }
        });

        searchField.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                searchQuery[0] = s == null ? "" : s.toString();
                renderAllRef[0].run();
            }
        });

        resetBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                selectedVoice[0] = "";
                useEdge[0] = true;
                useGemma[0] = true;
                gemmaPrompt[0] = "";
                gemmaSwitch.setChecked(true);
                promptInput.setText("");
                activeTab[0] = TAB_EXPLORE;
                renderAllRef[0].run();
            }
        });

        saveBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                recentSet.add(selectedVoice[0]);
                AppState.get().ttsVoiceFavorites = joinCsvSet(favSet);
                AppState.get().ttsVoiceRecents = joinCsvSet(recentSet);

                boolean changed = !selectedVoice[0].equals(AppState.get().ttsEdgeVoice)
                        || useEdge[0] != AppState.get().ttsUseEdgeAi
                        || useGemma[0] != AppState.get().ttsUseGemma
                        || !gemmaPrompt[0].equals(AppState.get().ttsGemmaPrompt == null ? "" : AppState.get().ttsGemmaPrompt);

                AppState.get().ttsEdgeVoice = selectedVoice[0];
                AppState.get().ttsUseEdgeAi = useEdge[0];
                AppState.get().ttsUseGemma = useGemma[0];
                AppState.get().ttsGemmaPrompt = gemmaPrompt[0];
                AppState.get().save(activity);

                if (changed) {
                    GemmaPageReader.clearCache();
                    if (TTSEngine.get().isPlaying() && dc != null) {
                        TTSEngine.get().stop();
                        TTSService.playPause(activity, dc);
                    }
                }
                if (onSaved != null) {
                    onSaved.run();
                }
                dialog.dismiss();
            }
        });

        renderAllRef[0].run();

        // Fetch full online Edge Neural voice catalog asynchronously
        final Handler uiHandler = new Handler(Looper.getMainLooper());
        new Thread(new Runnable() {
            @Override public void run() {
                final List<EdgeTtsClient.EdgeVoice> fetched = EdgeTtsClient.fetchVoices();
                if (fetched != null && fetched.size() > allVoices.size()) {
                    uiHandler.post(new Runnable() {
                        @Override public void run() {
                            if (!dialog.isShowing()) return;
                            allVoices.clear();
                            allVoices.add(autoEntry);
                            allVoices.addAll(fetched);
                            renderAllRef[0].run();
                        }
                    });
                }
            }
        }).start();

        dialog.setContentView(deckRoot);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.WHITE));
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
        }
        dialog.show();
    }

    private static View buildVoiceRow(final Context c,
                                      final EdgeTtsClient.EdgeVoice v,
                                      final String[] selectedVoice,
                                      final boolean[] useEdge,
                                      final Set<String> favSet,
                                      final Set<String> recentSet,
                                      final int[][] orbPalettes,
                                      final Runnable onChanged) {
        final boolean isSelected = useEdge[0] && v.shortName.equals(selectedVoice[0]);
        final boolean isFav = favSet.contains(v.shortName);

        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(Dips.dpToPx(10), Dips.dpToPx(10), Dips.dpToPx(10), Dips.dpToPx(10));
        if (isSelected) {
            GradientDrawable selBg = new GradientDrawable();
            selBg.setColor(Color.parseColor("#F5F7FA"));
            selBg.setCornerRadius(Dips.dpToPx(16));
            selBg.setStroke(Dips.dpToPx(1), Color.parseColor("#141416"));
            row.setBackground(selBg);
        }
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.bottomMargin = Dips.dpToPx(4);
        row.setLayoutParams(rowLp);

        // Gradient Orb Avatar (44dp)
        FrameLayout orbFrame = new FrameLayout(c);
        int[] pal = orbPalettes[Math.abs(v.shortName.hashCode()) % orbPalettes.length];
        GradientDrawable orbBg = new GradientDrawable(GradientDrawable.Orientation.TL_BR, pal);
        orbBg.setShape(GradientDrawable.OVAL);
        orbFrame.setBackground(orbBg);

        if (isSelected) {
            TextView badge = new TextView(c);
            badge.setText("✓");
            badge.setTextColor(Color.WHITE);
            badge.setTextSize(14);
            badge.setGravity(Gravity.CENTER);
            orbFrame.addView(badge, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        LinearLayout.LayoutParams orbLp = new LinearLayout.LayoutParams(Dips.dpToPx(44), Dips.dpToPx(44));
        orbLp.rightMargin = Dips.dpToPx(14);
        row.addView(orbFrame, orbLp);

        LinearLayout metaCol = new LinearLayout(c);
        metaCol.setOrientation(LinearLayout.VERTICAL);

        TextView nameTv = new TextView(c);
        nameTv.setText(v.shortName.isEmpty() ? v.friendlyName : formatShortVoiceName(v.shortName, c) + " — Expressive & Clear");
        nameTv.setTypeface(Typeface.DEFAULT_BOLD);
        nameTv.setTextSize(15f);
        nameTv.setTextColor(Color.parseColor("#141416"));
        nameTv.setSingleLine(true);

        TextView subTv = new TextView(c);
        String subtitle = v.shortName.isEmpty()
                ? "Iconic, Crisp and Resonant · Auto Neural"
                : (v.locale + " · " + v.gender + (v.shortName.contains("Multilingual") ? " · Multilingual Narrative" : " · Conversational & Warm"));
        subTv.setText(subtitle);
        subTv.setTextSize(12.5f);
        subTv.setTextColor(Color.parseColor("#6E6E77"));
        subTv.setSingleLine(true);

        metaCol.addView(nameTv);
        metaCol.addView(subTv);
        row.addView(metaCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageView heartIv = new ImageView(c);
        heartIv.setImageResource(isFav ? R.drawable.glyphicons_13_heart : R.drawable.glyphicons_9_heart_empty);
        TintUtil.setTintImageNoAlpha(heartIv, isFav ? TintUtil.color : Color.parseColor("#9CA3AF"));
        int hp = Dips.dpToPx(6);
        heartIv.setPadding(hp, hp, hp, hp);
        heartIv.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (favSet.contains(v.shortName)) {
                    favSet.remove(v.shortName);
                } else {
                    favSet.add(v.shortName);
                }
                onChanged.run();
            }
        });
        row.addView(heartIv, new LinearLayout.LayoutParams(Dips.dpToPx(34), Dips.dpToPx(34)));

        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                useEdge[0] = true;
                selectedVoice[0] = v.shortName;
                recentSet.add(v.shortName);
                onChanged.run();
            }
        });
        return row;
    }

    private static void addFilterDropdownSection(final Context c,
                                                 LinearLayout parent,
                                                 String label,
                                                 final String[] state,
                                                 final String[] options) {
        TextView heading = new TextView(c);
        heading.setText(label);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        heading.setTextSize(14);
        heading.setTextColor(Color.parseColor("#141416"));
        heading.setPadding(0, Dips.dpToPx(12), 0, Dips.dpToPx(6));
        parent.addView(heading);

        final TextView box = new TextView(c);
        box.setText(state[0] + "   ▾");
        box.setTextSize(14.5f);
        box.setTextColor(Color.parseColor("#141416"));
        box.setPadding(Dips.dpToPx(16), Dips.dpToPx(12), Dips.dpToPx(16), Dips.dpToPx(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(Dips.dpToPx(14));
        bg.setStroke(Dips.dpToPx(1), Color.parseColor("#E5E7EB"));
        box.setBackground(bg);
        box.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                int idx = Arrays.asList(options).indexOf(state[0]);
                idx = (idx + 1) % options.length;
                state[0] = options[idx];
                box.setText(state[0] + "   ▾");
            }
        });
        parent.addView(box, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private static void addFilterPillGroup(final Context c,
                                           LinearLayout parent,
                                           String label,
                                           final String[] state,
                                           final String[] options) {
        TextView heading = new TextView(c);
        heading.setText(label);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        heading.setTextSize(14);
        heading.setTextColor(Color.parseColor("#141416"));
        heading.setPadding(0, Dips.dpToPx(14), 0, Dips.dpToPx(8));
        parent.addView(heading);

        HorizontalScrollView hs = new HorizontalScrollView(c);
        hs.setHorizontalScrollBarEnabled(false);
        final LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);

        final List<TextView> pills = new ArrayList<TextView>();
        final Runnable refresh = new Runnable() {
            @Override public void run() {
                for (int i = 0; i < pills.size(); i++) {
                    boolean active = options[i].equals(state[0]);
                    GradientDrawable bg = new GradientDrawable();
                    bg.setColor(active ? Color.parseColor("#141416") : Color.parseColor("#F3F4F6"));
                    bg.setCornerRadius(Dips.dpToPx(18));
                    pills.get(i).setBackground(bg);
                    pills.get(i).setTextColor(active ? Color.WHITE : Color.parseColor("#141416"));
                }
            }
        };

        for (final String opt : options) {
            TextView p = createPillTab(c, opt);
            p.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    state[0] = opt;
                    refresh.run();
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Dips.dpToPx(36));
            lp.rightMargin = Dips.dpToPx(8);
            row.addView(p, lp);
            pills.add(p);
        }
        refresh.run();
        hs.addView(row);
        parent.addView(hs);
    }

    private static ImageView createCircleButton(Context c, int iconRes, int bgColor, int tintColor) {
        ImageView iv = new ImageView(c);
        iv.setImageResource(iconRes);
        int pad = Dips.dpToPx(9);
        iv.setPadding(pad, pad, pad, pad);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(bgColor);
        iv.setBackground(bg);
        TintUtil.setTintImageNoAlpha(iv, tintColor);
        return iv;
    }

    private static TextView createPillTab(Context c, String text) {
        TextView tv = new TextView(c);
        tv.setText(text);
        tv.setGravity(Gravity.CENTER);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextSize(13.5f);
        tv.setPadding(Dips.dpToPx(16), 0, Dips.dpToPx(16), 0);
        return tv;
    }
}
