# UI Reference Analysis & Unified Design System Specification

This document fulfills Step 1: an exhaustive screen-by-screen visual, typographic, color, layout, and interaction analysis of all **21 reference screenshots** stored in `docs/ui-references/`, drawn from two distinct reference apps:
1. **App A (`com.app_forge.tts_epub_reader` — 17 screenshots):** Warm editorial serif & dusty-rose (`#B46973` / `#FAF7F7`) book-centric PDF/EPUB reader.
2. **App B (`io.elevenlabs.readerapp` — 4 screenshots):** Crisp modern AI-voice audio player (`#FFFFFF` / `#111111` pill chips, avatar voice selector, dual-layer sentence+word highlighting, modern voice browser & filter sheets).

Following the individual descriptions, **Part 3** defines the **Unified Ideal Design System** combining the warm literary soul of App A with the flagship AI-narrator UX of App B for Librera Reader.

---

## Part 1: Detailed Screen-by-Screen Analysis — App A (`com.app_forge.tts_epub_reader`)

### Global Visual Identity of App A
- **Surface Palette:** Warm off-white / blush alabaster canvas (`#FAF7F7`), pure white cards/sheets (`#FFFFFF`), dusty rose primary brand accent (`#B46973`), soft rose container tint (`#F4E6E8` / `#F8EEF0`), deep charcoal primary text (`#231F20`), muted warm gray secondary text (`#7A7274`), subtle hairline dividers (`#E8E0E2`).
- **Typography:** Literary serif typeface (Georgia / Lora / Noto Serif style) used for titles, book names, headers, settings labels, and empty states — giving the app the feel of a printed book rather than a utility tool.
- **Elevation & Shapes:** Generous corner radii (`20dp–28dp` on bottom sheets and modals, `16dp` on squircle FABs and theme cards, `10dp–12dp` on book covers), soft diffused shadows, zero visual clutter.

---

### 1. `Screenshot_2026-09-23-09-07-38-375_com.app_forge.tts_epub_reader.jpg`
**Screen:** Main Book Reader + Active TTS Bottom Transport Sheet
- **Top App Bar (`56dp`, `#FAF7F7`):**
  - Left: Back arrow (`←`) + single-line serif book title (`Pearson Physics`, `18sp`, `#231F20`).
  - Right action icons (`24dp`, `#231F20`, evenly spaced):
    1. Search (`🔍`)
    2. Edit page layout / blocks (`≡✎`)
    3. Display / Typography (`TT`)
    4. Reader settings gear (`⚙`)
    5. Overflow menu (`⋮`)
- **Document Viewport:**
  - Light neutral gray backdrop (`#ECEAEB`) framing a crisp white page card with subtle drop shadow.
  - Active spoken region highlighted directly on the page as a rounded translucent dusty-rose rectangle (`fill #38B46973`, `1.5dp` stroke `#B46973`, `6dp` corner radius).
- **Bottom TTS Player Dock (`#FAF7F7`, flat clean sheet):**
  - **Row 1 (Progress & Quick Toggles):** Dusty-rose seekbar thumb (`16dp` circle `#B46973`) + active track (`#B46973`) + inactive track (`#CFC8CA`), followed by 3 icon toggles on the right: Crescent Moon (Sleep Timer), Headphones (Voice / Audio settings), Fullscreen corners (`⛶`).
  - **Row 2 (Primary Media Transport):** 5-button symmetrical row:
    - `<` (Previous page)
    - `|<` (Previous paragraph / sentence)
    - Center circular dark-charcoal Play/Pause FAB (`52dp` circle `#332F30`, white play triangle)
    - `>|` (Next paragraph / sentence)
    - `>` (Next page)
  - **Row 3 (Contextual Block / Field Bar):** Info `(i)`, dashed focus icon + rose caption `Resize / edit this field`, Trash (`🗑`), Plus in circle (`⊕`).
  - **Row 4 (Footer Status Strip):** Left serif `28 / 928` (`13sp`), right muted `[2.9%]`.

---

### 2. `Screenshot_2026-09-23-09-07-45-095_com.app_forge.tts_epub_reader.jpg`
**Screen:** In-Book Search (`Search Book`)
- **Header (`#B46973` dusty rose):** Status bar + toolbar seamlessly colored in dusty rose, white back arrow `←`, white serif title `Search Book` (`22sp`).
- **Search Input Bar:** White surface container with leading magnifying glass icon, floating dusty-rose small label `Search`, serif input cursor `Search...`, trailing `ABC` case-sensitivity toggle, and `1.5dp` dusty-rose bottom underline.
- **Body:** Warm `#FAF7F7` empty state with centered muted serif prompt `Search this book`.

---

### 3. `Screenshot_2026-09-23-09-07-51-318_com.app_forge.tts_epub_reader.jpg`
**Screen:** Page Layout / Reading Order Editor (`Edit layout ...` — Split View)
- **Header (`#B46973`):** White `←`, serif `Edit layout ...`, action icons: Add box (`⊞`), Expand/fit (`⤢`), Reset history (`↺`), Confirm checkmark (`✓`).
- **Top Half (Visual Page Preview):** PDF page rendered with rose-bordered bounding boxes (`#9E5862`) and numbered dusty-rose badges (`1`..`22`) indicating exact TTS reading sequence across sidebars, headings, paragraphs, and figures.
- **Bottom Half (Draggable Sheet with Handle):**
  - Centered pill drag handle (`36dp × 4dp`, `#B0A8AA`).
  - Vertical list of white rounded cards (`16dp` radius, subtle shadow):
    - Left: `36dp` dusty-rose circle with white sequence number (`1`, `2`, `3`).
    - Middle: Outlined rounded pill dropdown (`Header/footer`, `Heading`) + snippet of extracted text in serif (`01-PearsonPhys20-Chap01...`, `CHAPTER`).
    - Right: Delete trash icon (`🗑`) + drag reorder handle (`=`).

---

### 4. `Screenshot_2026-09-23-09-07-59-184_com.app_forge.tts_epub_reader.jpg`
**Screen:** Page Layout Editor — Expanded Card List
- Sheet pulled up so the visual page preview collapses to a compact top strip, exposing cards `3` through `8` (`Heading`, `Paragraph` pills with rose icon prefixes `T` and `≡`).

---

### 5. `Screenshot_2026-09-23-09-08-21-420_com.app_forge.tts_epub_reader.jpg`
**Screen:** Reader Settings Bottom Sheet — `Display` Tab (`Reading Theme`)
- **Container:** White rounded top-corners bottom sheet (`28dp` radius) with top drag pill and 3-tab header (`Display` | `Audio` | `Controls`), serif labels, active tab underlined by a `3dp` dusty-rose indicator bar.
- **Content (`Reading Theme`):** 3-column grid of rounded square theme swatches (`14dp` radius, `2.5dp` colored border matching each theme's accent, inner background + sample uppercase serif label):
  - `LIGHT`, `DARK`, `SEPIA`, `PAPER`, `OLED`, `HIGH CONTRAST`, `FOREST NIGHT`, `MIDNIGHT BLUE`, `COFFEE BEAN`, `LIGHT PURPLE`, `SAGE`, `MIST BLUE`, `ROSE` (bolded/selected), `SLATE`, `CREAM`, `INDIGO`, `EMERALD`, `PURPLE`, `CYAN`, `SLATES`.

---

### 6. `Screenshot_2026-09-23-09-08-25-617_com.app_forge.tts_epub_reader.jpg`
**Screen:** Reader Settings Bottom Sheet — `Audio` Tab
- **Preset Section:** Uppercase tracked serif subheader `VOICE SETTINGS FOR THIS BOOK`.
  - Selected preset chip `✓ Default` (soft rose fill `#F4DDE0`, dark text, `10dp` radius) next to outlined button `+ New`.
  - Helper note with `(i)` icon: *"Editing the default settings - changes apply to all books without a selected preset."*
- **Clean Settings Rows (Icon + Serif Label + Right Value):**
  - Speedometer icon | `Speech Speed` | `1.0x`
  - Waveform icon | `Pitch` | `1.11x`
  - Chip/CPU icon | `TTS Engine` | `Google Speech Services`
  - Globe icon | `Language` | `en-US`
  - Speaking person icon | `Voice` | `en-us-x-iol-local`

---

### 7. `Screenshot_2026-09-23-09-08-29-959_com.app_forge.tts_epub_reader.jpg`
**Screen:** Reader Settings Bottom Sheet — `Controls` Tab
- Spacious rows with leading `24dp` icons, multi-line serif descriptions, and Material 3 pill switches (checked = solid dusty rose `#B46973` track + white thumb; unchecked = white track + dark outline + dark thumb):
  - `Sleep Timer` — `Off`
  - `Highlight the sentence being read instead of underlining it` (ON)
  - `Lock progress bar while listening (disable progress navigation in audio mode)` (OFF)
  - `Auto-fullscreen while playback is active` (OFF)
  - `Skip headers, footers, and page numbers on PDF pages while reading` (ON)

---

### 8. `Screenshot_2026-09-23-09-08-39-947_com.app_forge.tts_epub_reader.jpg`
**Screen:** `Pages` Right-Side Navigation Drawer
- Slides in from the right (`~82%` screen width, `#FFFFFF`).
- Header: Large serif `Pages` (`24sp`) + `✕` close button.
- `Per row` control: Segmented pill button group (`1` | `2` | `3`), active segment `3` filled with `#F4DDE0`.
- 3-column grid of crisp bordered page thumbnails with centered serif page numbers (`1`..`12`) below each thumbnail.

---

### 9. `Screenshot_2026-09-23-09-08-48-185_com.app_forge.tts_epub_reader.jpg`
**Screen:** `Bookmarks` Left-Side Navigation Drawer
- Dusty-rose tall header (`#B46973`) with centered white serif title `Bookmarks`.
- Body (`#FFFFFF`): Rounded card (`12dp` radius, `#E6DFE0` `1dp` border) displaying `1. The text narrative provides...`, `✕` delete icon at top-right, dusty-rose `1.8%` progress at bottom-left, muted timestamp `Today 00:13` at bottom-right.

---

### 10. `Screenshot_2026-09-23-09-08-54-782_com.app_forge.tts_epub_reader.jpg`
**Screen:** Help / Onboarding Modal (`Adjusting text detection areas`)
- Centered floating white dialog (`28dp` corner radius) over dimmed scrim.
- Large 2-line serif title, spacious icon+paragraph legend explaining reader actions, and a minimal dusty-rose text button `Got it` at bottom-right.

---

### 11. `Screenshot_2026-09-23-09-09-24-247_com.app_forge.tts_epub_reader.jpg`
**Screen:** Main Library Home Screen (`Library`)
- **Canvas:** Warm `#FAF7F7`.
- **Top Search & Action Bar:**
  - Minimalist borderless row: `🔍` icon + serif placeholder `Search books...` on the left; Filter/Tune sliders icon, Grid/Columns icon, and `⋮` overflow icon on the right.
- **Secondary Filter Strip:**
  - Star outline (`☆` favorites filter), Multi-select stacked-cards icon (`❐`), and `+ filter by tag` subtle text trigger.
- **Book Grid (3-column proportionate cover grid):**
  - Rounded book cover (`10dp` radius) with subtle `⋮` menu on cover top-right and dark translucent pill badge `PDF` at bottom-left.
  - Thin rounded progress bar directly beneath the cover (`4dp` height, `#CFC8CA` track / `#B46973` progress).
  - Centered serif book title below (`Pearson Physics`, `calculus volume 1 WEB`, 2 lines max, no noisy file path/size clutter).
- **Floating Action Button:** Rounded squircle (`56dp`, `16dp` radius) in dusty rose `#B46973` with white `+` at bottom-right.
- **Bottom Navigation Bar (`#FFFFFF` flat bar with subtle top hairline):**
  - Clean 2-tab layout (or minimal tabs): `Library` (active dusty-rose book icon + rose serif label) and `More` (muted `•••` + gray serif label).

---

### 12. `Screenshot_2026-09-23-09-09-33-051_com.app_forge.tts_epub_reader.jpg`
**Screen:** Library Multi-Select Contextual Bar
- Top bar transforms into `✕  1 selected` with right action icons: Star (`☆`), Tag (`🏷`), Red Trash (`🗑`), Select-All double check (`✓✓`).
- Selected book cover gets a `2.5dp` dusty-rose outline + filled dusty-rose checkmark circle at top-right; unselected books show a translucent dark circle outline.

---

### 13. `Screenshot_2026-09-23-09-09-39-673_com.app_forge.tts_epub_reader.jpg`
**Screen:** Library Active Search State
- Keyboard raised smoothly; bottom navigation hides while the dusty-rose squircle `+` FAB floats cleanly above the keyboard.

---

### 14. `Screenshot_2026-09-23-09-09-45-080_com.app_forge.tts_epub_reader.jpg`
**Screen:** `Filter by tag` Bottom Sheet
- White `28dp` rounded bottom sheet with drag handle, bold serif `Filter by tag` header, muted `Clear` action, friendly empty state message, hairline divider, and `+  New tag` action row.

---

### 15. `Screenshot_2026-09-23-09-09-50-274_com.app_forge.tts_epub_reader.jpg`
**Screen:** Sort Popup Menu
- Clean white rounded card menu (`12dp` radius, soft elevation) anchored top-right with `✓  Sort by last read` and `Sort by title` in serif typography.

---

### 16. `Screenshot_2026-09-23-09-09-55-954_com.app_forge.tts_epub_reader.jpg`
**Screen:** `More` / `ABOUT` Screen
- Uppercase tracked serif section header `ABOUT`.
- Clean row `🛡 Privacy Policy`.
- Two soft blush-pink callout cards (`#F6EAEB` fill, `1dp` `#DEC4C8` border, `16dp` radius) with expressive icons (`⭐ Enjoying the app? Leave a review!` and `💬 Found a bug or have an idea?`).

---

### 17. `Screenshot_2026-09-23-09-10-06-952_com.app_forge.tts_epub_reader.jpg`
**Screen:** Empty Library State
- Centered muted book illustration (`64dp`), `20sp` dark serif `Your library is empty`, and secondary muted serif hint `Tap the + button below to import your first epub / pdf / txt file.`

---

## Part 2: Detailed Screen-by-Screen Analysis — App B (`io.elevenlabs.readerapp`)

### Global Visual Identity of App B
- **Surface Palette:** Crisp pure white (`#FFFFFF`), soft cool-gray pill containers (`#F2F3F5`), high-contrast jet-black primary pills/CTAs (`#111111`), sky-blue dual-level reading highlight (`#E1F3FE` sentence block + `#6FD0FC` active word highlight).
- **Typography:** Clean modern geometric sans-serif for controls, timecodes, and voice metadata; ultra-legible high-x-height body text with generous line height (`1.55x`) for effortless listening-along.
- **Signature UX Strengths:** Rich AI narrator/persona identity (avatar + persona pill right on the player bar), effortless voice discovery with filter chips, and distraction-free audio transport (`-15s` / `Play` / `+30s` / `1x` speed / AI persona chip).

---

### 18. `Screenshot_2026-09-23-09-10-47-728_io.elevenlabs.readerapp.jpg`
**Screen:** `Select a voice` — AI Voice & Persona Discovery Sheet
- **Top Header:** Bold `Select a voice` (`22sp`) on left; three circular `#F2F3F5` `40dp` icon buttons on right: Search (`🔍`), Filters (`⊶`), Close (`✕`).
- **Category Filter Chips (Horizontal Scroll):**
  - Active chip: solid black stadium pill (`#111111`) with white icon + bold white text (`Explore`).
  - Inactive chips: `#F2F3F5` stadium pills (`Recents`, `Favorites`, custom palette).
- **Voice List (`Trending voices`):**
  - Each row has a `48dp` circular gradient/portrait avatar, bold name (`Josh`, `Anika`), 2-line descriptive style/use-case subtitle (`Teacher For Kids • Narrative & Story`, `Clear, Warm And Professional • Conversational`), and a trailing heart (`♡`) favorite button.
- **`Design your own narrator` Section:**
  - Prominent `+` black circle CTA `Create new voice — Design your perfect voice in seconds` (directly maps to our custom **Gemma Persona / Reading Style Prompt** builder!).
- ** Sticky Footer Action Bar:** Two equal-width rounded buttons (`14dp` radius): light gray `Reset` and solid dark `Save`.

---

### 19. `Screenshot_2026-09-23-09-10-55-442_io.elevenlabs.readerapp.jpg`
**Screen:** Voice `Filters` Sheet
- Clean grouped filter chips (`#F2F3F5` rounded pills) organized under bold section headers:
  - `Sort by`: `Trending`, `Latest`, `Most Popular`
  - `Languages`: Full-width bordered card row `Filter by language   32 >`
  - `Best for`: `Narrative & Story`, `Conversational`, `Characters & Animation`, `Informative & Educational`, `Entertainment & TV`
  - `Age` & `Gender`: `Young`, `Middle Aged`, `Old` / `Male`, `Female`, `Neutral`
- Sticky bottom bar: `Reset` + `Apply filters`.

---

### 20. `Screenshot_2026-09-23-09-11-00-978_io.elevenlabs.readerapp.jpg`
**Screen:** Instant Voice Search Modal
- Full-width `#F2F3F5` stadium search bar (`🔍 Search`) + circular `✕` dismiss button, centered minimal empty state (`Search for a voice`), and persistent `Reset` / `Save` footer.

---

### 21. `Screenshot_2026-11-28-12-02-08-040_io.elevenlabs.readerapp.jpg`
**Screen:** Active AI Reader & Persona Audio Player (`Albert Einstein™`)
- **Minimalist Top Bar:** Collapse chevron `⌄`, centered document title, `•••` menu.
- **Dual-Layer Synchronized Highlighting + Edge Fade:**
  - Past/future lines at top and bottom gently fade out so the listener's eye locks onto the active paragraph.
  - **Sentence/Paragraph container highlight:** Soft rounded highlight box around the entire active sentence/segment.
  - **Word-level highlight:** Crisp darker highlight pill directly on the exact spoken word (`root`).
- **Floating Quick-Action Pills (Right Edge):** Table of contents pill and AI sparkle chat/prompt button (`💬✨`).
- **Modern Bottom AI Audio Player:**
  - **Progress Bar:** Clean thin scrubber track with elapsed time (`47:53`), remaining time (`45m left`), and total duration (`21:10`) underneath.
  - **Primary Transport Row (5 balanced controls):**
    1. Sleep timer moon (`🌙 zzz`)
    2. Rewind / Previous segment (`↺ 15` / prev)
    3. Large central Play/Pause button (`▶`)
    4. Forward / Next segment (`↻ 30` / next)
    5. Instant Speed multiplier button (`1x`)
  - **Bottom Narrator & Persona Bar:**
    - Left: AI Sound / Gemma Style Sparkle icon (`🔊✨`)
    - **Center Signature Element — Narrator / Persona Pill:** Outlined stadium pill with circular portrait/avatar + active persona/voice name (`Albert Einstein™`, `Physics Teacher`, `Dmitry Neural`, etc.) — tapping opens the Voice & Gemma Persona Selector!
    - Right: Bookmark ribbon icon (`🔖`).

---

## Part 3: Synthesis — How We Merge App A + App B into Our Ideal Librera Reader

To create the ideal reading & AI-listening experience, we fuse **App A's warm literary rose-and-serif aesthetic & clean book/reader architecture** with **App B's flagship AI narrator player, voice browser, and persona pill**:

1. **Unified Warm Editorial Palette & Serif Typography (from App A):**
   - Default app theme adopts the warm alabaster surface (`#FAF7F7`), pure white cards/sheets (`#FFFFFF`), dusty-rose primary accent (`#B46973`), soft blush containers (`#F4E6E8`), deep charcoal ink (`#231F20`), and literary serif headings/book titles across Library, Top Bars, Drawers, and Bottom Sheets — while keeping dark/OLED/sepia themes cleanly supported.
2. **Clean Minimalist Library Experience (from App A):**
   - Borderless top `"Search books..."` bar with clean filter, grid, and overflow icons (removing heavy colored blocks and cluttered toolbars).
   - Clean 3-column book cards: rounded cover, subtle format badge (`PDF` / `EPUB`), slim dusty-rose reading progress bar directly under the cover, and centered serif book title.
   - Dusty-rose squircle `+` FAB and clean white bottom navigation bar with active dusty-rose icon/label tint.
3. **Clean Reader Chrome + Dual-Layer Highlighting (App A + App B):**
   - Clean `#FAF7F7` top reader bar (`←`, serif Book Title, Search `🔍`, Typography `TT`, Settings `⚙`, Menu `⋮`).
   - Rounded dusty-rose / sky-tinted translucent highlight on the page with smooth word & visual-block highlighting.
4. **Flagship Hybrid Bottom AI Audio Player Dock (App A palette + App B layout):**
   - Replaces the old cramped `tts_mp3_line` strip when reading aloud!
   - Warm white/alabaster rounded sheet with:
     - Dusty-rose progress scrubber + page/progress labels (`28 / 928` & `[2.9%]`).
     - 5-control transport row: **Sleep Timer (`🌙`)**, **Prev Page/Segment (`⏮`)**, **Large Center Play/Pause Circle (`▶` / `⏸`)**, **Next Page/Segment (`⏭`)**, **Speed (`1.0x`)**.
     - **Bottom Narrator & Gemma Persona Row (from App B):**
       - Left: **Gemma AI Sparkle (`✨`)** toggle/prompt shortcut
       - Center: **Interactive Persona & Voice Pill** (avatar badge + active persona/voice label, e.g. `Albert Einstein • Andrew Neural` or `Учитель физики • Dmitry Neural`)
       - Right: **Quick Bookmark (`🔖`)** & Stop/Close (`✕`).
5. **Unified Bottom-Sheet TTS, Voice & Gemma Persona Studio (App A tabs + App B Voice/Persona Studio):**
   - Rounded `28dp` white sheet with drag handle and App A's clean tabbed navigation (`Audio & AI` | `Voices` | `Controls`), dusty-rose switches,App B's `Design your own narrator` Gemma prompt card + persona chips (`Default`, `Physics Teacher`, `Albert Einstein`, `Storyteller`), and a searchable/filterable Edge Neural Voice selector with gender/language filter pills!
