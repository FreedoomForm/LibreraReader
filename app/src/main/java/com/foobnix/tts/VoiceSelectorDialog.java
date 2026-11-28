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
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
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
import java.util.List;
import java.util.Locale;

/**
 * Unified AI Voice & Narrator Persona Selector sheet fusing:
 * - ElevenLabs Reader ("Select a voice", category filter chips, avatar voice rows,
 *   "Design your own narrator", Reset / Save sticky footer)
 * - App A's warm editorial dusty-rose (#B46973) & literary serif typography.
 */
public final class VoiceSelectorDialog {

    private static final int FILTER_ALL = 0;
    private static final int FILTER_FEMALE = 1;
    private static final int FILTER_MALE = 2;
    private static final int FILTER_MULTILINGUAL = 3;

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
                persona = p.length() > 18 ? p.substring(0, 18).trim() + "…" : p;
            }
            return persona + " • " + voiceLabel;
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
            return c.getString(R.string.tts_edge_voice_auto);
        }
        String s = shortName.trim();
        int lastDash = s.lastIndexOf('-');
        if (lastDash > 0 && lastDash + 1 < s.length()) {
            s = s.substring(lastDash + 1);
        }
        s = s.replace("MultilingualNeural", " Multi")
             .replace("Neural", "");
        return s.trim();
    }

    public static void show(final Activity activity,
                            final DocumentController dc,
                            final Runnable onSaved) {
        if (activity == null || activity.isFinishing()) {
            return;
        }

        final boolean isDark = AppState.get().appTheme == AppState.THEME_DARK
                || AppState.get().appTheme == AppState.THEME_DARK_OLED
                || !AppState.get().isDayNotInvert;

        final int bgSheet = isDark ? Color.parseColor("#1C1C20") : Color.parseColor("#FAF7F7");
        final int bgCard = isDark ? Color.parseColor("#27272D") : Color.WHITE;
        final int inkPrimary = isDark ? Color.parseColor("#F3F1F2") : Color.parseColor("#231F20");
        final int inkSecondary = isDark ? Color.parseColor("#A59FA2") : Color.parseColor("#736B6D");
        final int roseAccent = TintUtil.color;
        final int chipInactiveBg = isDark ? Color.parseColor("#2E2E35") : Color.parseColor("#EFECEB");
        final int chipActiveBg = isDark ? roseAccent : Color.parseColor("#141416");
        final int borderStroke = isDark ? Color.parseColor("#383840") : Color.parseColor("#E6DFE1");

        // Working draft state (committed on Save or reverted on Reset)
        final String[] selectedVoice = new String[]{AppState.get().ttsEdgeVoice == null ? "" : AppState.get().ttsEdgeVoice};
        final boolean[] useEdge = new boolean[]{AppState.get().ttsUseEdgeAi};
        final boolean[] useGemma = new boolean[]{AppState.get().ttsUseGemma};
        final String[] gemmaPrompt = new String[]{AppState.get().ttsGemmaPrompt == null ? "" : AppState.get().ttsGemmaPrompt};
        final int[] activeFilter = new int[]{FILTER_ALL};
        final String[] searchQuery = new String[]{""};

        final Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable sheetBg = new GradientDrawable();
        sheetBg.setColor(bgSheet);
        float r = Dips.dpToPx(26);
        sheetBg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        root.setBackground(sheetBg);
        root.setPadding(Dips.dpToPx(18), Dips.dpToPx(10), Dips.dpToPx(18), Dips.dpToPx(14));

        // Top drag handle
        View dragPill = new View(activity);
        GradientDrawable dragBg = new GradientDrawable();
        dragBg.setColor(isDark ? Color.parseColor("#55555E") : Color.parseColor("#CFC8CA"));
        dragBg.setCornerRadius(Dips.dpToPx(4));
        dragPill.setBackground(dragBg);
        LinearLayout.LayoutParams dragLp = new LinearLayout.LayoutParams(Dips.dpToPx(38), Dips.dpToPx(4));
        dragLp.gravity = Gravity.CENTER_HORIZONTAL;
        dragLp.bottomMargin = Dips.dpToPx(10);
        root.addView(dragPill, dragLp);

        // Header Row: "Select a voice & narrator" + Circular Search Toggle + Close X
        LinearLayout headerRow = new LinearLayout(activity);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleView = new TextView(activity);
        titleView.setText(R.string.ai_select_voice_title);
        titleView.setTypeface(Typeface.SERIF, Typeface.BOLD);
        titleView.setTextSize(20);
        titleView.setTextColor(inkPrimary);
        headerRow.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final EditText searchInput = new EditText(activity);
        searchInput.setVisibility(View.GONE);
        searchInput.setHint(R.string.ai_search_voices_hint);
        searchInput.setHintTextColor(inkSecondary);
        searchInput.setTextColor(inkPrimary);
        searchInput.setSingleLine(true);
        searchInput.setTextSize(14);
        GradientDrawable searchBg = new GradientDrawable();
        searchBg.setColor(chipInactiveBg);
        searchBg.setCornerRadius(Dips.dpToPx(20));
        searchInput.setBackground(searchBg);
        searchInput.setPadding(Dips.dpToPx(14), Dips.dpToPx(8), Dips.dpToPx(14), Dips.dpToPx(8));

        ImageView searchBtn = createCircleIconButton(activity, R.drawable.glyphicons_28_search, chipInactiveBg, inkPrimary);
        LinearLayout.LayoutParams searchBtnLp = new LinearLayout.LayoutParams(Dips.dpToPx(36), Dips.dpToPx(36));
        searchBtnLp.rightMargin = Dips.dpToPx(8);
        headerRow.addView(searchBtn, searchBtnLp);

        ImageView closeBtn = createCircleIconButton(activity, R.drawable.glyphicons_599_menu_close, chipInactiveBg, inkPrimary);
        closeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        headerRow.addView(closeBtn, new LinearLayout.LayoutParams(Dips.dpToPx(36), Dips.dpToPx(36)));
        root.addView(headerRow);

        LinearLayout.LayoutParams searchInputLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        searchInputLp.topMargin = Dips.dpToPx(10);
        root.addView(searchInput, searchInputLp);

        searchBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean show = searchInput.getVisibility() != View.VISIBLE;
                searchInput.setVisibility(show ? View.VISIBLE : View.GONE);
                if (!show) {
                    searchInput.setText("");
                    Keyboards.close(searchInput);
                } else {
                    searchInput.requestFocus();
                }
            }
        });

        // Category Filter Pills (Explore | Female | Male | Multilingual)
        HorizontalScrollView filterScroll = new HorizontalScrollView(activity);
        filterScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout filterRow = new LinearLayout(activity);
        filterRow.setOrientation(LinearLayout.HORIZONTAL);
        filterRow.setPadding(0, Dips.dpToPx(10), 0, Dips.dpToPx(8));

        final TextView chipAll = createFilterChip(activity, activity.getString(R.string.ai_filter_all));
        final TextView chipFemale = createFilterChip(activity, activity.getString(R.string.ai_filter_female));
        final TextView chipMale = createFilterChip(activity, activity.getString(R.string.ai_filter_male));
        final TextView chipMulti = createFilterChip(activity, activity.getString(R.string.ai_filter_multilingual));
        final TextView[] filterChips = new TextView[]{chipAll, chipFemale, chipMale, chipMulti};
        for (TextView chip : filterChips) {
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Dips.dpToPx(34));
            clp.rightMargin = Dips.dpToPx(8);
            filterRow.addView(chip, clp);
        }
        filterScroll.addView(filterRow);
        root.addView(filterScroll);

        // "Design your own narrator (Gemma AI)" Collapsible Studio Card
        LinearLayout narratorCard = new LinearLayout(activity);
        narratorCard.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cardDrawable = new GradientDrawable();
        cardDrawable.setColor(bgCard);
        cardDrawable.setCornerRadius(Dips.dpToPx(16));
        cardDrawable.setStroke(Dips.dpToPx(1), borderStroke);
        narratorCard.setBackground(cardDrawable);
        int p12 = Dips.dpToPx(12);
        narratorCard.setPadding(p12, p12, p12, p12);

        LinearLayout narratorHeader = new LinearLayout(activity);
        narratorHeader.setOrientation(LinearLayout.HORIZONTAL);
        narratorHeader.setGravity(Gravity.CENTER_VERTICAL);

        TextView plusCircle = new TextView(activity);
        plusCircle.setText("✨");
        plusCircle.setTextSize(13);
        plusCircle.setGravity(Gravity.CENTER);
        GradientDrawable plusBg = new GradientDrawable();
        plusBg.setShape(GradientDrawable.OVAL);
        plusBg.setColor(roseAccent);
        plusCircle.setBackground(plusBg);
        plusCircle.setTextColor(Color.WHITE);
        LinearLayout.LayoutParams plusLp = new LinearLayout.LayoutParams(Dips.dpToPx(34), Dips.dpToPx(34));
        plusLp.rightMargin = Dips.dpToPx(10);
        narratorHeader.addView(plusCircle, plusLp);

        LinearLayout narratorTitles = new LinearLayout(activity);
        narratorTitles.setOrientation(LinearLayout.VERTICAL);
        TextView nTitle = new TextView(activity);
        nTitle.setText(R.string.ai_design_narrator_title);
        nTitle.setTypeface(Typeface.SERIF, Typeface.BOLD);
        nTitle.setTextColor(inkPrimary);
        nTitle.setTextSize(14);
        TextView nSub = new TextView(activity);
        nSub.setText(R.string.ai_design_narrator_subtitle);
        nSub.setTextColor(inkSecondary);
        nSub.setTextSize(11.5f);
        narratorTitles.addView(nTitle);
        narratorTitles.addView(nSub);
        narratorHeader.addView(narratorTitles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final SwitchCompat gemmaToggle = new SwitchCompat(activity);
        gemmaToggle.setChecked(useGemma[0]);
        narratorHeader.addView(gemmaToggle);
        narratorCard.addView(narratorHeader);

        final LinearLayout gemmaDetails = new LinearLayout(activity);
        gemmaDetails.setOrientation(LinearLayout.VERTICAL);
        gemmaDetails.setVisibility(useGemma[0] ? View.VISIBLE : View.GONE);

        HorizontalScrollView personaScroll = new HorizontalScrollView(activity);
        personaScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout personaRow = new LinearLayout(activity);
        personaRow.setOrientation(LinearLayout.HORIZONTAL);
        personaRow.setPadding(0, Dips.dpToPx(8), 0, Dips.dpToPx(6));

        final EditText promptEdit = new EditText(activity);
        promptEdit.setText(gemmaPrompt[0]);
        promptEdit.setHint(R.string.tts_gemma_prompt_hint);
        promptEdit.setHintTextColor(inkSecondary);
        promptEdit.setTextColor(inkPrimary);
        promptEdit.setTextSize(12.5f);
        promptEdit.setMinLines(2);
        promptEdit.setMaxLines(3);
        GradientDrawable promptBg = new GradientDrawable();
        promptBg.setColor(chipInactiveBg);
        promptBg.setCornerRadius(Dips.dpToPx(12));
        promptEdit.setBackground(promptBg);
        promptEdit.setPadding(Dips.dpToPx(10), Dips.dpToPx(8), Dips.dpToPx(10), Dips.dpToPx(8));
        promptEdit.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                gemmaPrompt[0] = s == null ? "" : s.toString();
            }
        });

        String[][] presets = new String[][]{
                {activity.getString(R.string.tts_gemma_preset_default), ""},
                {activity.getString(R.string.tts_gemma_preset_physics), activity.getString(R.string.tts_gemma_preset_physics_prompt)},
                {activity.getString(R.string.tts_gemma_preset_einstein), activity.getString(R.string.tts_gemma_preset_einstein_prompt)},
                {activity.getString(R.string.tts_gemma_preset_storyteller), activity.getString(R.string.tts_gemma_preset_storyteller_prompt)}
        };
        for (final String[] preset : presets) {
            TextView pChip = createFilterChip(activity, preset[0]);
            GradientDrawable pBg = new GradientDrawable();
            pBg.setColor(isDark ? Color.parseColor("#35282C") : Color.parseColor("#F5E4E7"));
            pBg.setCornerRadius(Dips.dpToPx(16));
            pChip.setBackground(pBg);
            pChip.setTextColor(isDark ? Color.WHITE : roseAccent);
            pChip.setTextSize(12);
            pChip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    promptEdit.setText(preset[1]);
                    promptEdit.setSelection(preset[1].length());
                    gemmaPrompt[0] = preset[1];
                }
            });
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Dips.dpToPx(30));
            plp.rightMargin = Dips.dpToPx(6);
            personaRow.addView(pChip, plp);
        }
        personaScroll.addView(personaRow);
        gemmaDetails.addView(personaScroll);
        gemmaDetails.addView(promptEdit, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        narratorCard.addView(gemmaDetails);

        gemmaToggle.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(android.widget.CompoundButton buttonView, boolean isChecked) {
                useGemma[0] = isChecked;
                if (isChecked) {
                    useEdge[0] = true;
                }
                gemmaDetails.setVisibility(isChecked ? View.VISIBLE : View.GONE);
            }
        });
        narratorHeader.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                gemmaToggle.setChecked(!gemmaToggle.isChecked());
            }
        });

        LinearLayout.LayoutParams narratorLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        narratorLp.bottomMargin = Dips.dpToPx(10);
        root.addView(narratorCard, narratorLp);

        // Section Title: "Neural Voices"
        TextView voicesHeading = new TextView(activity);
        voicesHeading.setText(R.string.ai_trending_voices_title);
        voicesHeading.setTypeface(Typeface.SERIF, Typeface.BOLD);
        voicesHeading.setTextSize(15);
        voicesHeading.setTextColor(inkPrimary);
        voicesHeading.setPadding(Dips.dpToPx(2), Dips.dpToPx(2), Dips.dpToPx(2), Dips.dpToPx(6));
        root.addView(voicesHeading);

        // Voice ListView
        final List<EdgeTtsClient.EdgeVoice> allVoices = new ArrayList<EdgeTtsClient.EdgeVoice>();
        // Entry 0 = Auto voice
        final EdgeTtsClient.EdgeVoice autoEntry = new EdgeTtsClient.EdgeVoice(
                "", "auto", "Auto", activity.getString(R.string.tts_edge_voice_auto));
        allVoices.add(autoEntry);
        allVoices.addAll(EdgeTtsClient.builtInFallbackVoices());

        final List<EdgeTtsClient.EdgeVoice> filteredVoices = new ArrayList<EdgeTtsClient.EdgeVoice>(allVoices);

        ListView listView = new ListView(activity);
        listView.setDivider(new ColorDrawable(Color.TRANSPARENT));
        listView.setDividerHeight(Dips.dpToPx(6));
        listView.setSelector(new ColorDrawable(Color.TRANSPARENT));

        final int[][] avatarPalettes = new int[][]{
                {Color.parseColor("#B46973"), Color.parseColor("#4A3041")},
                {Color.parseColor("#38BDF8"), Color.parseColor("#3B82F6")},
                {Color.parseColor("#D97757"), Color.parseColor("#7C3AED")},
                {Color.parseColor("#10B981"), Color.parseColor("#0F766E")},
                {Color.parseColor("#F59E0B"), Color.parseColor("#B45309")}
        };

        final BaseAdapter adapter = new BaseAdapter() {
            @Override
            public int getCount() {
                return filteredVoices.size();
            }

            @Override
            public Object getItem(int position) {
                return filteredVoices.get(position);
            }

            @Override
            public long getItemId(int position) {
                return position;
            }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                final EdgeTtsClient.EdgeVoice v = filteredVoices.get(position);
                boolean isSelected = useEdge[0] && v.shortName.equals(selectedVoice[0]);

                LinearLayout row = new LinearLayout(activity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                int padH = Dips.dpToPx(12);
                int padV = Dips.dpToPx(10);
                row.setPadding(padH, padV, padH, padV);

                GradientDrawable rowBg = new GradientDrawable();
                rowBg.setColor(bgCard);
                rowBg.setCornerRadius(Dips.dpToPx(14));
                rowBg.setStroke(Dips.dpToPx(isSelected ? 2 : 1), isSelected ? roseAccent : borderStroke);
                row.setBackground(rowBg);

                // Circular gradient avatar
                TextView avatar = new TextView(activity);
                int[] pal = avatarPalettes[Math.abs(v.shortName.hashCode()) % avatarPalettes.length];
                GradientDrawable avBg = new GradientDrawable(
                        GradientDrawable.Orientation.TL_BR, pal);
                avBg.setShape(GradientDrawable.OVAL);
                avatar.setBackground(avBg);
                avatar.setGravity(Gravity.CENTER);
                avatar.setTextColor(Color.WHITE);
                avatar.setTypeface(Typeface.DEFAULT_BOLD);
                avatar.setTextSize(13);
                String init = v.shortName.isEmpty()
                        ? "AI"
                        : formatShortVoiceName(v.shortName, activity);
                if (init.length() > 2) init = init.substring(0, 2).toUpperCase(Locale.ROOT);
                avatar.setText(init);
                LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(Dips.dpToPx(42), Dips.dpToPx(42));
                avLp.rightMargin = Dips.dpToPx(12);
                row.addView(avatar, avLp);

                LinearLayout metaCol = new LinearLayout(activity);
                metaCol.setOrientation(LinearLayout.VERTICAL);
                TextView nameTv = new TextView(activity);
                nameTv.setText(v.shortName.isEmpty() ? v.friendlyName : formatShortVoiceName(v.shortName, activity));
                nameTv.setTypeface(Typeface.SERIF, Typeface.BOLD);
                nameTv.setTextColor(inkPrimary);
                nameTv.setTextSize(15);

                TextView subTv = new TextView(activity);
                String desc = v.shortName.isEmpty()
                        ? "Automatic language & voice matching • Neural"
                        : (v.locale + " • " + v.gender + (v.shortName.contains("Multilingual") ? " • Multilingual Narrative" : " • Expressive Neural"));
                subTv.setText(desc);
                subTv.setTextColor(inkSecondary);
                subTv.setTextSize(12);
                subTv.setSingleLine(true);

                metaCol.addView(nameTv);
                metaCol.addView(subTv);
                row.addView(metaCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView checkBadge = new TextView(activity);
                checkBadge.setGravity(Gravity.CENTER);
                checkBadge.setText(isSelected ? "✓" : "");
                checkBadge.setTextColor(Color.WHITE);
                checkBadge.setTextSize(12);
                GradientDrawable chkBg = new GradientDrawable();
                chkBg.setShape(GradientDrawable.OVAL);
                if (isSelected) {
                    chkBg.setColor(roseAccent);
                } else {
                    chkBg.setColor(Color.TRANSPARENT);
                    chkBg.setStroke(Dips.dpToPx(1), borderStroke);
                }
                checkBadge.setBackground(chkBg);
                row.addView(checkBadge, new LinearLayout.LayoutParams(Dips.dpToPx(24), Dips.dpToPx(24)));

                row.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View view) {
                        useEdge[0] = true;
                        selectedVoice[0] = v.shortName;
                        notifyDataSetChanged();
                    }
                });
                return row;
            }
        };
        listView.setAdapter(adapter);

        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(listView, listLp);

        final Runnable applyFilter = new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < filterChips.length; i++) {
                    boolean active = (i == activeFilter[0]);
                    GradientDrawable bg = new GradientDrawable();
                    bg.setColor(active ? chipActiveBg : chipInactiveBg);
                    bg.setCornerRadius(Dips.dpToPx(18));
                    filterChips[i].setBackground(bg);
                    filterChips[i].setTextColor(active ? Color.WHITE : inkPrimary);
                }
                filteredVoices.clear();
                String q = searchQuery[0].trim().toLowerCase(Locale.ROOT);
                for (EdgeTtsClient.EdgeVoice ev : allVoices) {
                    if (activeFilter[0] == FILTER_FEMALE && !ev.shortName.isEmpty()
                            && !"female".equalsIgnoreCase(ev.gender)) {
                        continue;
                    }
                    if (activeFilter[0] == FILTER_MALE && !ev.shortName.isEmpty()
                            && !"male".equalsIgnoreCase(ev.gender)) {
                        continue;
                    }
                    if (activeFilter[0] == FILTER_MULTILINGUAL && !ev.shortName.isEmpty()
                            && !ev.shortName.toLowerCase(Locale.ROOT).contains("multilingual")) {
                        continue;
                    }
                    if (!q.isEmpty()) {
                        String hay = (ev.shortName + " " + ev.friendlyName + " " + ev.locale + " " + ev.gender)
                                .toLowerCase(Locale.ROOT);
                        if (!hay.contains(q)) {
                            continue;
                        }
                    }
                    filteredVoices.add(ev);
                }
                adapter.notifyDataSetChanged();
            }
        };

        for (int i = 0; i < filterChips.length; i++) {
            final int idx = i;
            filterChips[i].setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    activeFilter[0] = idx;
                    applyFilter.run();
                }
            });
        }

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                searchQuery[0] = s == null ? "" : s.toString();
                applyFilter.run();
            }
        });

        applyFilter.run();

        // Fetch full online Edge Neural voice catalog in background so all 300+ voices appear seamlessly
        final Handler uiHandler = new Handler(Looper.getMainLooper());
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<EdgeTtsClient.EdgeVoice> fetched = EdgeTtsClient.fetchVoices();
                if (fetched != null && fetched.size() > allVoices.size()) {
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!dialog.isShowing()) return;
                            allVoices.clear();
                            allVoices.add(autoEntry);
                            allVoices.addAll(fetched);
                            applyFilter.run();
                        }
                    });
                }
            }
        }).start();

        // Sticky Bottom Bar: "Reset" + "Save" (App B ElevenLabs style)
        LinearLayout bottomRow = new LinearLayout(activity);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        bottomRow.setPadding(0, Dips.dpToPx(12), 0, Dips.dpToPx(4));

        TextView resetBtn = new TextView(activity);
        resetBtn.setText(R.string.ai_reset);
        resetBtn.setGravity(Gravity.CENTER);
        resetBtn.setTypeface(Typeface.DEFAULT_BOLD);
        resetBtn.setTextSize(15);
        resetBtn.setTextColor(inkPrimary);
        GradientDrawable resetBg = new GradientDrawable();
        resetBg.setColor(chipInactiveBg);
        resetBg.setCornerRadius(Dips.dpToPx(14));
        resetBtn.setBackground(resetBg);
        resetBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                selectedVoice[0] = "";
                useEdge[0] = true;
                useGemma[0] = true;
                gemmaPrompt[0] = "";
                gemmaToggle.setChecked(true);
                promptEdit.setText("");
                activeFilter[0] = FILTER_ALL;
                searchInput.setText("");
                applyFilter.run();
            }
        });

        TextView saveBtn = new TextView(activity);
        saveBtn.setText(R.string.ai_apply_save);
        saveBtn.setGravity(Gravity.CENTER);
        saveBtn.setTypeface(Typeface.DEFAULT_BOLD);
        saveBtn.setTextSize(15);
        saveBtn.setTextColor(Color.WHITE);
        GradientDrawable saveBg = new GradientDrawable();
        saveBg.setColor(roseAccent);
        saveBg.setCornerRadius(Dips.dpToPx(14));
        saveBtn.setBackground(saveBg);
        saveBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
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

        LinearLayout.LayoutParams resetLp = new LinearLayout.LayoutParams(0, Dips.dpToPx(46), 1f);
        resetLp.rightMargin = Dips.dpToPx(10);
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(0, Dips.dpToPx(46), 1f);
        bottomRow.addView(resetBtn, resetLp);
        bottomRow.addView(saveBtn, saveLp);
        root.addView(bottomRow);

        dialog.setContentView(root);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            WindowManager.LayoutParams wlp = w.getAttributes();
            wlp.gravity = Gravity.BOTTOM;
            wlp.width = WindowManager.LayoutParams.MATCH_PARENT;
            wlp.height = (int) (Dips.screenHeight() * 0.84f);
            w.setAttributes(wlp);
        }
        dialog.show();
    }

    private static ImageView createCircleIconButton(Context context, int iconRes, int bgColor, int tintColor) {
        ImageView iv = new ImageView(context);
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

    private static TextView createFilterChip(Context context, String label) {
        TextView tv = new TextView(context);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextSize(13);
        tv.setPadding(Dips.dpToPx(16), 0, Dips.dpToPx(16), 0);
        return tv;
    }
}
