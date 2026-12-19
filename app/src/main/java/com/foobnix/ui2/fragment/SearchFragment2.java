package com.foobnix.ui2.fragment;

import static com.foobnix.pdf.info.AppsConfig.SEARCH_FRAGMENT_WORKER_NAME;
import static com.foobnix.pdf.info.AppsConfig.WORKER_POLICY;

import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.DialogInterface.OnDismissListener;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.MenuItem;
import android.view.MenuItem.OnMenuItemClickListener;
import android.view.View;
import android.view.View.OnClickListener;
import android.view.View.OnLongClickListener;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.ArrayAdapter;
import android.widget.AutoCompleteTextView;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.graphics.ColorUtils;
import androidx.core.util.Pair;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.recyclerview.widget.RecyclerView.OnScrollListener;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;

import com.foobnix.LibreraApp;
import com.foobnix.android.utils.Apps;
import com.foobnix.android.utils.BaseItemLayoutAdapter;
import com.foobnix.android.utils.Dips;
import com.foobnix.android.utils.Keyboards;
import com.foobnix.android.utils.LOG;
import com.foobnix.android.utils.ResultResponse;
import com.foobnix.android.utils.StringDB;
import com.foobnix.android.utils.TxtUtils;
import com.foobnix.android.utils.Views;
import com.foobnix.dao2.FileMeta;
import com.foobnix.model.AppData;
import com.foobnix.model.AppProfile;
import com.foobnix.model.AppState;
import com.foobnix.pdf.info.Android6;
import com.foobnix.pdf.info.AppsConfig;
import com.foobnix.pdf.info.ExtUtils;
import com.foobnix.pdf.info.IMG;
import com.foobnix.pdf.info.Prefs;
import android.util.TypedValue;
import com.foobnix.pdf.SlidingTabLayout;
import com.foobnix.pdf.info.R;
import com.foobnix.pdf.info.TintUtil;
import com.foobnix.pdf.info.view.AlertDialogs;
import com.foobnix.pdf.info.view.EditTextHelper;
import com.foobnix.pdf.info.view.KeyCodeDialog;
import com.foobnix.pdf.info.view.MyPopupMenu;
import com.foobnix.pdf.info.widget.DialogTranslateFromTo;
import com.foobnix.pdf.info.wrapper.PopupHelper;
import com.foobnix.pdf.search.activity.msg.MessageSyncFinish;
import com.foobnix.pdf.search.activity.msg.NotifyAllFragments;
import com.foobnix.pdf.search.activity.msg.OpenTagMessage;
import com.foobnix.pdf.search.activity.msg.SearchMetaMsg;
import com.foobnix.sys.TempHolder;
import com.foobnix.ui2.AdsFragmentActivity;
import com.foobnix.ui2.AppDB;
import com.foobnix.ui2.AppDB.SEARCH_IN;
import com.foobnix.ui2.AppDB.SORT_BY;
import com.foobnix.ui2.BooksService;
import com.foobnix.ui2.MainTabs2;
import com.foobnix.ui2.adapter.AuthorsAdapter2;
import com.foobnix.ui2.adapter.FileMetaAdapter;
import com.foobnix.work.CheckDeletedBooksWorker;
import com.foobnix.work.SearchAllBooksWorker;
import com.foobnix.work.SelfTestWorker;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EmptyStackException;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.Stack;

public class SearchFragment2 extends UIFragment<FileMeta> {

    public static final String EMPTY_ID = "\u00A0";
    public static final Pair<Integer, Integer> PAIR =
            new Pair<Integer, Integer>(R.string.library, R.drawable.ic_editorial_library_book);
    private static final String CMD_KEYCODE = "@@keycode_config";
    private static final String CMD_EDIT_AUTO_COMPLETE = "@@edit_autocomple";
    private static final String CMD_MARGIN = "@@keycode_margin";

    public static int NONE = -1;
    public static List<FileMeta> cacheItems;
    final Set<String> autocomplitions = new HashSet<String>();
    public int prevLibModeAuthors = NONE;
    public int rememberPos = 0;
    FileMetaAdapter searchAdapter;
    AuthorsAdapter2 authorsAdapter;
    TextView countBooks, layoutErrorOnRestart, editorialFilterByTag, multiSelectCountText;
    Handler handler;
    ImageView sortBy, sortOrder, myAutoCompleteImage, cleanFilter, menu2, editorialSearchIcon,
            editorialFilterFavorites, editorialFilterSeries, fabImportBook,
            multiSelectClose, multiSelectAll, multiSelectStar, multiSelectTag, multiSelectDelete;
    View onRefresh, secondTopPanel, layoutError, editorialSearchContainer, editorialEmptyLibraryState,
            editorialMultiSelectBar, editorialSearchTopRow, editorialFilterStrip;
    AutoCompleteTextView searchEditText;
    int countTitles = 0;
    Runnable hideKeyboard = new Runnable() {

        @Override public void run() {
            Keyboards.close(searchEditText);
            Keyboards.hideNavigation(getActivity());
        }
    };
    Runnable saveAutoComplete = new Runnable() {

        @Override public void run() {
            String txt = searchEditText.getText()
                                       .toString()
                                       .trim();
            if (TxtUtils.isNotEmpty(txt) && !txt.startsWith("@@") && !StringDB.contains(AppState.get().myAutoCompleteDb,
                    txt)) {
                if (!searchAdapter.getItemsList()
                                  .isEmpty()) {
                    StringDB.add(AppState.get().myAutoCompleteDb, txt, (db) -> AppState.get().myAutoCompleteDb = db);
                    autocomplitions.add(txt);
                    updateFilterListAdapter();
                    myAutoCompleteImage.setVisibility(View.VISIBLE);
                }

            }

        }
    };
    BroadcastReceiver broadcastReceiver = new BroadcastReceiver() {

        @Override public void onReceive(Context context, Intent intent) {

            if (BooksService.RESULT_SEARCH_FINISH.equals(intent.getStringExtra(Intent.EXTRA_TEXT))) {
                searchAndOrderAsync();
                setSearchHint(R.string.library);
                onRefresh.setActivated(true);

                if (AppsConfig.IS_LOG) {
                    setSearchHint(Apps.getApplicationName(getContext()));
                }

            } else if (BooksService.RESULT_SEARCH_COUNT.equals(intent.getStringExtra(Intent.EXTRA_TEXT))) {
                int count = intent.getIntExtra("android.intent.extra.INDEX", 0);
                if (count > 0) {
                    countBooks.setText("" + count);
                }
                setSearchHint(R.string.searching_please_wait_);
                onRefresh.setActivated(false);
            } else if (BooksService.RESULT_BUILD_LIBRARY.equals(intent.getStringExtra(Intent.EXTRA_TEXT))) {
                onRefresh.setActivated(false);
                setSearchHint(R.string.extracting_information_from_books);
            } else if (BooksService.RESULT_SEARCH_MESSAGE_TXT.equals(intent.getStringExtra(Intent.EXTRA_TEXT))) {
                setSearchHint(intent.getStringExtra("TEXT"));
            } else if (BooksService.RESULT_NOTIFY_ALL.equals(intent.getStringExtra(Intent.EXTRA_TEXT))) {
                TempHolder.listHash++;
                EventBus.getDefault()
                        .post(new NotifyAllFragments());
            }
        }

    };
    Runnable sortAndSeach = new Runnable() {

        @Override public void run() {
            recyclerView.scrollToPosition(0);
            searchAndOrderAsync();
        }
    };
    private final TextWatcher filterTextWatcher = new TextWatcher() {

        @Override public void afterTextChanged(final Editable s) {
            AppState.get().searchQuery = s.toString();
        }

        @Override
        public void beforeTextChanged(final CharSequence s, final int start, final int count, final int after) {
        }

        @Override public void onTextChanged(final CharSequence s, final int start, final int before, final int count) {
            if (//
                    AppState.get().libraryMode == AppState.MODE_GRID || //
                            AppState.get().libraryMode == AppState.MODE_LIST || //
                            AppState.get().libraryMode == AppState.MODE_LIST_COMPACT || //
                            AppState.get().libraryMode == AppState.MODE_COVERS//
            ) {
                handler.removeCallbacks(sortAndSeach);
                handler.removeCallbacks(hideKeyboard);
                if (s.toString()
                     .trim()
                     .length() == 0) {
                    handler.postDelayed(sortAndSeach, 250);
                    handler.postDelayed(hideKeyboard, 2000);
                } else {
                    handler.postDelayed(sortAndSeach, 1000);
                }
            }
            myAutoCompleteImage.setVisibility(View.GONE);
            handler.removeCallbacks(saveAutoComplete);

            if (StringDB.contains(AppState.get().myAutoCompleteDb, s.toString()
                                                                    .trim())) {
                myAutoCompleteImage.setVisibility(View.VISIBLE);
            } else {
                handler.postDelayed(saveAutoComplete, 10000);
            }

        }

    };
    boolean isOnTop = false;
    private String NO_SERIES = ":no-series";
    private String NO_DATE = "---";
    private Stack<String> prevText = new Stack<String>();
    private ImageView onGridlList;
    ResultResponse<String> onAuthorSeriesClick = new ResultResponse<String>() {

        @Override public boolean onResultRecive(String result) {
            rememberPos = ((LinearLayoutManager) recyclerView.getLayoutManager()).findLastVisibleItemPosition();
            onMetaInfoClick(SEARCH_IN.getByMode(AppState.get().libraryMode), result);
            return false;
        }
    };
    ResultResponse<String> onAuthorClick = new ResultResponse<String>() {

        @Override public boolean onResultRecive(String result) {
            onMetaInfoClick(SEARCH_IN.AUTHOR, result);
            return false;
        }
    };
    ResultResponse<String> onSeriesClick = new ResultResponse<String>() {

        @Override public boolean onResultRecive(String result) {
            if (result.contains(NO_SERIES)) {
                onMetaInfoClick(SEARCH_IN.getByPrefix(searchEditText.getText()
                                                                    .toString()), result);
            } else {
                onMetaInfoClick(SEARCH_IN.SERIES, result);
            }
            return false;
        }
    };

    @Override public Pair<Integer, Integer> getNameAndIconRes() {
        return PAIR;
    }

    @Override public void onTintChanged() {
        boolean isLightEditorial = AppState.get().appTheme == AppState.THEME_LIGHT && SlidingTabLayout.isFloating();
        if (isLightEditorial && getId() == R.id.pager) {
            styleEditorialLightHeader();
            return;
        }
        TintUtil.setBackgroundFillColor(secondTopPanel, TintUtil.color);

        int color =
                (AppState.get().appTheme == AppState.THEME_DARK_OLED || AppState.get().appTheme == AppState.THEME_DARK) ?
                        Color.WHITE : TintUtil.color;
        TintUtil.setTintImageNoAlpha(menu2, color);

        int colorTheme = TintUtil.getColorInDayNighth();
        colorTheme = ColorUtils.setAlphaComponent(colorTheme, 230);

        TintUtil.setUITextColor(countBooks, colorTheme);

        TintUtil.setTintImageNoAlpha(cleanFilter, colorTheme);
        TintUtil.setTintImageNoAlpha(myAutoCompleteImage, colorTheme);

        if (editorialSearchContainer != null) {
            editorialSearchContainer.setBackgroundColor(Color.TRANSPARENT);
        }

        if (AppState.get().appTheme == AppState.THEME_DARK_OLED || (AppState.get().appTheme == AppState.THEME_DARK && TintUtil.color == Color.BLACK)) {
            searchEditText.setBackgroundResource(R.drawable.bg_search_edit_night);
            menu2.setBackgroundResource(R.drawable.bg_search_edit_night);

        } else {
            searchEditText.setBackgroundResource(R.drawable.bg_search_edit);
            menu2.setBackgroundResource(R.drawable.bg_search_edit);
        }
        TintUtil.setStrokeColor(searchEditText, TintUtil.color);
        TintUtil.setStrokeColor(menu2, TintUtil.color);

        TintUtil.setUITextColor(searchEditText, colorTheme);

        styleFilterLineOnTint();
    }

    private void styleEditorialLightHeader() {
        int inkPrimary = Color.parseColor("#3D3839");
        int inkSecondary = Color.parseColor("#555052");
        int inkHint = Color.parseColor("#8A8385");
        secondTopPanel.setBackgroundColor(Color.TRANSPARENT);
        if (editorialSearchContainer != null) {
            editorialSearchContainer.setBackgroundColor(Color.TRANSPARENT);
        }
        searchEditText.setBackgroundColor(Color.TRANSPARENT);
        searchEditText.setTextColor(Color.parseColor("#231F20"));
        searchEditText.setHintTextColor(inkHint);
        countBooks.setTextColor(inkHint);
        countBooks.setVisibility(View.GONE);
        if (editorialSearchIcon != null) {
            TintUtil.setTintImageNoAlpha(editorialSearchIcon, inkSecondary);
        }
        if (sortBy != null) sortBy.setImageResource(R.drawable.ic_editorial_sliders);
        if (onGridlList != null) onGridlList.setImageResource(R.drawable.ic_editorial_grid_2x2);
        for (ImageView icon : new ImageView[]{sortBy, onGridlList, (ImageView) onRefresh, menu2}) {
            if (icon != null) {
                TintUtil.setTintImageNoAlpha(icon, inkPrimary);
            }
        }
        TintUtil.setTintImageNoAlpha(cleanFilter, inkSecondary);
        TintUtil.setTintImageNoAlpha(myAutoCompleteImage, TintUtil.color);
        if (editorialFilterFavorites != null) {
            editorialFilterFavorites.setImageResource(R.drawable.ic_editorial_star_outline);
            TintUtil.setTintImageNoAlpha(editorialFilterFavorites, inkSecondary);
        }
        if (editorialFilterSeries != null) {
            editorialFilterSeries.setImageResource(R.drawable.ic_editorial_books_stack);
            TintUtil.setTintImageNoAlpha(editorialFilterSeries, inkSecondary);
        }
        if (editorialFilterByTag != null) {
            editorialFilterByTag.setTextColor(Color.parseColor("#6E6A6B"));
        }
        if (fabImportBook != null) {
            TintUtil.setBackgroundFillColor(fabImportBook, TintUtil.color);
            TintUtil.setTintImageNoAlpha(fabImportBook, Color.WHITE);
        }
    }

    private void setSearchHint(int resId) {
        if (resId == R.string.library) {
            setSearchHint(getString(R.string.editorial_search_books_hint));
            return;
        }
        setSearchHint(getString(resId));
    }

    private void setSearchHint(CharSequence hint) {
        boolean isLightEditorial = AppState.get().appTheme == AppState.THEME_LIGHT && SlidingTabLayout.isFloating();
        if (isLightEditorial) {
            searchEditText.setHint(hint);
        } else {
            searchEditText.setHint(hint == null ? null : hint.toString().toUpperCase(Locale.getDefault()));
        }
    }

    /**
     * The filter line stands on the tint band the header is painted in, not on the page, so
     * it is drawn to be read against it: the menu the same white as the buttons on the far
     * side, and the field a rounded well with its words in white, rather than a boxed-out
     * rectangle with a border cutting it from the colour it sits on.
     */
    private void styleFilterLineOnTint() {
        if (getId() != R.id.pager) {
            return;
        }
        menu2.setBackgroundResource(R.drawable.bg_round_press);
        TintUtil.setTintImageNoAlpha(menu2, Color.WHITE);

        // The buttons stand on the bar itself. Their own panel was a second, solid block of
        // the same tint laid over a bar the page shows through - a darker patch with an
        // edge of its own, right where the bar was meant to read as one surface.
        secondTopPanel.setBackgroundColor(Color.TRANSPARENT);

        searchEditText.setBackgroundResource(R.drawable.bg_search_round);
        searchEditText.setPadding(Dips.DP_15,
                                  searchEditText.getPaddingTop(),
                                  searchEditText.getPaddingRight(),
                                  searchEditText.getPaddingBottom());
        TintUtil.setUITextColor(searchEditText, Color.WHITE);
        countBooks.setTextColor(Color.WHITE);
        TintUtil.setTintImageNoAlpha(cleanFilter, Color.WHITE);
        TintUtil.setTintImageNoAlpha(myAutoCompleteImage, Color.WHITE);
    }

    public void onGridList() {
        onGridList(AppState.get().libraryMode, onGridlList, searchAdapter, authorsAdapter);
    }

    public void initAutocomplition() {
        autocomplitions.clear();
        for (SEARCH_IN search : AppDB.SEARCH_IN.values()) {
            if (search == SEARCH_IN.SERIES) {
                autocomplitions.add(search.getDotPrefix() + " *");
            } else {
                autocomplitions.add(search.getDotPrefix());
            }
        }

        autocomplitions.add(CMD_KEYCODE);
        autocomplitions.add(CMD_MARGIN);
        autocomplitions.add(CMD_EDIT_AUTO_COMPLETE);

        autocomplitions.addAll(StringDB.asList(AppState.get().myAutoCompleteDb));

        updateFilterListAdapter();
    }

    public void updateFilterListAdapter() {
        try {
            ArrayList<String> list = new ArrayList<String>(autocomplitions);
            Collections.sort(list);
            ArrayAdapter<String> adapter =
                    new ArrayAdapter<String>(getActivity(), android.R.layout.simple_spinner_dropdown_item, list);
            searchEditText.setAdapter(adapter);
            searchEditText.setThreshold(1);
        } catch (Exception e) {
            LOG.e(e);
        }

    }

    @Override public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.fragment_search2, container, false);

//        String greet = (String) (Object) new Greeting().greet();
//        Toast.makeText(getActivity(), greet,Toast.LENGTH_LONG).show();

        LOG.d("Context-SF-getContext", getContext());
        LOG.d("Context-SF-getApplicationContext", getActivity().getApplicationContext());
        LOG.d("Context-SF-getBaseContext", getActivity().getBaseContext());
        LOG.d("Context-SF-LibreraApp.context", LibreraApp.context);

        LOG.d("SearchFragment2 onCreateView");

        NO_SERIES = " (" + getString(R.string.without_series) + ")";
        NO_DATE = getString(R.string.no_date);

        handler = new Handler(Looper.getMainLooper());

        secondTopPanel = view.findViewById(R.id.secondTopPanel);
        editorialSearchContainer = view.findViewById(R.id.editorialSearchContainer);
        editorialSearchIcon = (ImageView) view.findViewById(R.id.editorialSearchIcon);
        editorialFilterFavorites = (ImageView) view.findViewById(R.id.editorialFilterFavorites);
        editorialFilterSeries = (ImageView) view.findViewById(R.id.editorialFilterSeries);
        editorialFilterByTag = (TextView) view.findViewById(R.id.editorialFilterByTag);
        editorialEmptyLibraryState = view.findViewById(R.id.editorialEmptyLibraryState);
        fabImportBook = (ImageView) view.findViewById(R.id.fabImportBook);
        editorialMultiSelectBar = view.findViewById(R.id.editorialMultiSelectBar);
        editorialSearchTopRow = view.findViewById(R.id.editorialSearchTopRow);
        editorialFilterStrip = view.findViewById(R.id.editorialFilterStrip);
        multiSelectCountText = (TextView) view.findViewById(R.id.multiSelectCountText);
        multiSelectClose = (ImageView) view.findViewById(R.id.multiSelectClose);
        multiSelectAll = (ImageView) view.findViewById(R.id.multiSelectAll);
        multiSelectStar = (ImageView) view.findViewById(R.id.multiSelectStar);
        multiSelectTag = (ImageView) view.findViewById(R.id.multiSelectTag);
        multiSelectDelete = (ImageView) view.findViewById(R.id.multiSelectDelete);
        countBooks = (TextView) view.findViewById(R.id.countBooks);
        onRefresh = view.findViewById(R.id.onRefresh);
        onRefresh.setActivated(true);
        cleanFilter = (ImageView) view.findViewById(R.id.cleanFilter);
        sortBy = (ImageView) view.findViewById(R.id.sortBy);
        sortOrder = (ImageView) view.findViewById(R.id.sortOrder);
        menu2 = (ImageView) view.findViewById(R.id.menu2);
        myAutoCompleteImage = (ImageView) view.findViewById(R.id.myAutoCompleteImage);
        searchEditText = (AutoCompleteTextView) view.findViewById(R.id.filterLine);
        recyclerView = (RecyclerView) view.findViewById(R.id.recyclerView);

        View layoutOnGrant = view.findViewById(R.id.layoutOnGrant);
        boolean isLightEditorialGrant = AppState.get().appTheme == AppState.THEME_LIGHT && SlidingTabLayout.isFloating();
        Views.visible(layoutOnGrant, !isLightEditorialGrant && !Android6.canWrite(getContext()) && getArguments()!=Bundle.EMPTY);
        layoutOnGrant.setOnClickListener(v -> Android6.checkPermissions(getActivity(), false));

        layoutError = view.findViewById(R.id.layoutError);
        layoutErrorOnRestart = view.findViewById(R.id.layoutErrorOnRestart);
        layoutError.setVisibility(View.GONE);

        layoutError.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                onRefresh.performClick();
            }
        });

        onRefresh.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) {
                if (BooksService.isRunning) {
                    Toast.makeText(getActivity(), R.string.please_wait_books_are_being_processed_, Toast.LENGTH_SHORT)
                         .show();
                    return true;
                }
                if (AppState.get().isShowTestBooks) {
                    AlertDialogs.showDialog(getActivity(), "Run the self-test? " + AppData.getTestFileName()
                                                                                          .getName(),
                            getString(R.string.ok), new Runnable() {

                                @Override public void run() {
                                    // BooksService.startForeground(getActivity(), BooksService.ACTION_RUN_SELF_TEST);
                                    getActivity().getWindow()
                                                 .addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                                    OneTimeWorkRequest workRequest =
                                            new OneTimeWorkRequest.Builder(SelfTestWorker.class).build();

                                    //WorkManager.getInstance(getContext()).enqueue(workRequest);
                                    WorkManager.getInstance(getContext())

                                               .enqueueUniqueWork(SEARCH_FRAGMENT_WORKER_NAME, WORKER_POLICY,
                                                       workRequest);

                                }
                            }, null);
                }
                return true;
            }
        });

        if (AppState.get().appTheme == AppState.THEME_DARK_OLED || (AppState.get().appTheme == AppState.THEME_DARK && TintUtil.color == Color.BLACK)) {
            searchEditText.setBackgroundResource(R.drawable.bg_search_edit_night);
        }

        myAutoCompleteImage.setVisibility(View.GONE);

        searchEditText.addTextChangedListener(filterTextWatcher);
        searchEditText.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        EditTextHelper.enableKeyboardSearch(searchEditText, new Runnable() {

            @Override public void run() {
                Keyboards.close(searchEditText);
                Keyboards.hideNavigation(getActivity());
            }
        });

        searchAdapter = new FileMetaAdapter();

        authorsAdapter = new AuthorsAdapter2();

        onGridlList = (ImageView) view.findViewById(R.id.onGridList);
        onGridlList.setOnClickListener(new OnClickListener() {

            @Override public void onClick(View v) {
                popupMenu(onGridlList);
            }
        });

        onRefresh.setOnClickListener(new OnClickListener() {

            @Override public void onClick(View v) {

                if (!onRefresh.isActivated()) {
                    Toast.makeText(getActivity(), R.string.extracting_information_from_books, Toast.LENGTH_LONG)
                         .show();
                    return;
                }
                // The folders are managed in the preferences panel; this button only rebuilds
                // the library from the folders already listed there, without asking again.
                Prefs.get()
                     .remove(AppProfile.getCurrent(), 0);
                layoutError.setVisibility(View.GONE);
                recyclerView.scrollToPosition(0);
                seachAll();
                ((AdsFragmentActivity) SearchFragment2.this.getActivity()).showInterstitialNoFinish();
            }
        });

        cleanFilter.setOnClickListener(new OnClickListener() {

            @Override public void onClick(View v) {
                searchEditText.setText("");
                recyclerView.scrollToPosition(0);
                searchAndOrderAsync();
            }
        });

        sortBy.setOnClickListener(new OnClickListener() {

            @Override public void onClick(View v) {
                sortByPopup(v);
            }
        });

        // The sort button says which way round the list runs; a long press turns it round.
        sortBy.setOnLongClickListener(new OnLongClickListener() {

            @Override public boolean onLongClick(View v) {
                AppState.get().isSortAsc = !AppState.get().isSortAsc;
                recyclerView.scrollToPosition(0);
                searchAndOrderAsync();
                return true;
            }
        });
        sortOrder.setVisibility(View.GONE);

        bindAdapter(searchAdapter);
        setupMultiSelectBehavior();

        searchAdapter.setOnAuthorClickListener(onAuthorClick);
        searchAdapter.setOnSeriesClickListener(onSeriesClick);

        authorsAdapter.setOnItemClickListener(onAuthorSeriesClick);

        if (AppState.get().isRestoreSearchQuery && !TxtUtils.isEmpty(AppState.get().searchQuery)) {
            searchEditText.setText(AppState.get().searchQuery);
        }

        onGridList();

        boolean errorExist = Prefs.get()
                                  .isErrorExist(AppProfile.getCurrent(), 0);

        layoutError.setVisibility(errorExist ? View.VISIBLE : View.GONE);
        if (BooksService.isRunning) {
            layoutError.setVisibility(View.GONE);
        }

        if (errorExist) {
            searchAndOrderAsync();
        } else {
            long count = AppProfile.bookCount;
            LOG.d("worker-starts", "cound-db", count);
            if (count == 0) {
                seachAll();
            } else {
                checkForDeleteBooks();
                searchAndOrderAsync();
            }
        }

        initAutocomplition();
        onTintChanged();

        recyclerView.addOnScrollListener(new OnScrollListener() {
            @Override public void onScrolled(RecyclerView recyclerView, int dx, int dy) {
                super.onScrolled(recyclerView, dx, dy);
            }
        });

        myAutoCompleteImage.setOnClickListener(new OnClickListener() {

            @Override public void onClick(View v) {
                showAutoCompleteDialog();
            }
        });

        menu2.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View view) {
                showEditorialOverflowPopup(view);
            }
        });

        cleanFilter.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                searchEditText.setText("");
                searchAndOrderAsync();
            }
        });

        if (editorialFilterFavorites != null) {
            editorialFilterFavorites.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    if (getActivity() instanceof MainTabs2) {
                        int favIdx = com.foobnix.pdf.info.wrapper.UITab.getCurrentTabIndex(
                                com.foobnix.pdf.info.wrapper.UITab.StarsFragment);
                        androidx.viewpager.widget.ViewPager vp = getActivity().findViewById(R.id.pager);
                        if (vp != null && favIdx >= 0 && favIdx < vp.getAdapter().getCount()) {
                            vp.setCurrentItem(favIdx, true);
                            return;
                        }
                    }
                    List<FileMeta> stars = AppData.get().getAllFavoriteFiles(false);
                    if (!stars.isEmpty()) {
                        searchAdapter.clearItems();
                        searchAdapter.getItemsList().addAll(stars);
                        searchAdapter.notifyDataSetChanged();
                        showBookCount();
                    } else {
                        Toast.makeText(getActivity(), R.string.favorites, Toast.LENGTH_SHORT).show();
                    }
                }
            });
        }

        if (editorialFilterSeries != null) {
            editorialFilterSeries.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    if (AppState.get().libraryMode == AppState.MODE_AUTHORS) {
                        AppState.get().libraryMode = AppState.MODE_GRID;
                    } else {
                        AppState.get().libraryMode = AppState.MODE_AUTHORS;
                    }
                    onGridList();
                    searchAndOrderAsync();
                }
            });
        }

        if (editorialFilterByTag != null) {
            editorialFilterByTag.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    showEditorialTagFilterSheet();
                }
            });
        }

        if (fabImportBook != null) {
            fabImportBook.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    if (getActivity() == null) return;
                    com.foobnix.pdf.info.widget.ChooserDialogFragment
                            .chooseFile(getActivity(), "")
                            .setOnSelectListener(new com.foobnix.android.utils.ResultResponse2<String, android.app.Dialog>() {
                                @Override
                                public boolean onResultRecive(String filePath, android.app.Dialog dialog) {
                                    if (dialog != null) {
                                        dialog.dismiss();
                                    }
                                    if (TxtUtils.isNotEmpty(filePath)) {
                                        ExtUtils.openFile(getActivity(), new FileMeta(filePath));
                                    }
                                    return false;
                                }
                            });
                }
            });
        }

        LocalBroadcastManager.getInstance(getActivity())
                             .registerReceiver(broadcastReceiver, new IntentFilter(BooksService.INTENT_NAME));

        return view;

    }

    @Subscribe(threadMode = ThreadMode.MAIN) public void showResult(MessageSyncFinish event) {
        layoutError.setVisibility(AppDB.get()
                                       .getCount() == 0 ? View.VISIBLE : View.GONE);

    }

    public void showAutoCompleteDialog() {

        final AlertDialog.Builder builder = new AlertDialog.Builder(getActivity());
        builder.setTitle(R.string.search_history_and_autocomplete);

        final ListView list = new ListView(getActivity());

        final List<String> items = new ArrayList<String>(StringDB.asList(AppState.get().myAutoCompleteDb));
        Collections.sort(items);
        BaseItemLayoutAdapter<String> adapter =
                new BaseItemLayoutAdapter<String>(getActivity(), R.layout.path_item, items) {
                    @Override public void populateView(View layout, int position, final String item) {
                        TextView text = layout.findViewById(R.id.browserPath);
                        ImageView delete = layout.findViewById(R.id.delete);

                        text.setText(item);

                        delete.setOnClickListener(new OnClickListener() {

                            @Override public void onClick(View v) {
                                autocomplitions.remove(item);
                                items.remove(item);

                                StringDB.delete(AppState.get().myAutoCompleteDb, item,
                                        (db) -> AppState.get().myAutoCompleteDb = db);
                                notifyDataSetChanged();
                            }
                        });
                        layout.setOnClickListener(new OnClickListener() {

                            @Override public void onClick(View v) {
                                searchEditText.setText(item);
                                searchAndOrderAsync();
                            }
                        });

                    }
                };

        list.setAdapter(adapter);

        builder.setView(list);

        builder.setPositiveButton(R.string.close, new AlertDialog.OnClickListener() {

            @Override public void onClick(DialogInterface dialog, int which) {
            }
        });

        AlertDialog create = builder.create();
        create.setOnDismissListener(new OnDismissListener() {

            @Override public void onDismiss(DialogInterface dialog) {
                Keyboards.hideNavigation(getActivity());
            }
        });
        create.show();

        Keyboards.close(getActivity());

    }

    @Override public void onResume() {
        super.onResume();
        menu2.setVisibility(getActivity().findViewById(R.id.imageMenu1) == null ? View.GONE : View.VISIBLE);
    }

    @Override public void onStop() {
        super.onStop();
    }

    @Subscribe
    public void onMetaClick(SearchMetaMsg msg){
        onMetaInfoClick(msg.mode, msg.text);
    }

    private void onMetaInfoClick(SEARCH_IN mode, String result) {
        if (mode == SEARCH_IN.SERIES && !result.startsWith(EMPTY_ID)) {
            result = StringDB.EXACTMATCHCHAR + result + StringDB.EXACTMATCHCHAR;
        }

        searchEditText.setText(mode.getDotPrefix() + " " + result);
        AppState.get().libraryMode = AppState.get().previousLibraryMode;
        onGridList();
        searchAndOrderAsync();
    }

    private void seachAll() {
        try {
            LOG.d("SeachFragment2", "seachAll");
            searchAdapter.clearItems();
            searchAdapter.notifyDataSetChanged();
            IMG.clearMemoryCache();
            IMG.clearDiscCache();
            //BooksService.startForeground(getActivity(), BooksService.ACTION_SEARCH_ALL);

            SearchAllBooksWorker.run(getActivity());

        } catch (Exception e) {
            LOG.e(e);
        }
    }

    public void checkForDeleteBooks() {
        try {
            if (!AppState.get().isScanOnLaunch) {
                LOG.d("checkForDeleteBooks", "skip");
                return;
            }
            LOG.d("checkForDeleteBooks", "run");
            //BooksService.startForeground(getActivity(), BooksService.ACTION_REMOVE_DELETED);
            OneTimeWorkRequest workRequest = new OneTimeWorkRequest.Builder(CheckDeletedBooksWorker.class).build();
            WorkManager.getInstance(getContext())
                       .enqueueUniqueWork(SEARCH_FRAGMENT_WORKER_NAME, WORKER_POLICY, workRequest);
            //LOG.d("MessageWorker-Status checkForDeleteBooks");
        } catch (Exception e) {
            LOG.e(e);
        }
    }

    @Override public void onTextRecive(String txt) {
        searchAndOrderExteral(txt);
    }

    public void searchAndOrderExteral(String text) {
        if (searchEditText != null) {
            searchEditText.setText(text);
            searchAndOrderAsync();
        }

    }

    public void searchAndOrderAsync() {
        LOG.d("SeachFragment2", "searchAndOrderAsync");

        if (Apps.isDestroyedActivity(getActivity())) {
            return;
        }
        setSearchHint(R.string.msg_loading);
        boolean isLightEditorial = AppState.get().appTheme == AppState.THEME_LIGHT && SlidingTabLayout.isFloating();
        if (isLightEditorial) {
            sortBy.setImageResource(R.drawable.ic_editorial_sliders);
            TintUtil.setTintImageNoAlpha(sortBy, Color.parseColor("#3D3839"));
        } else {
            sortBy.setImageResource(AppState.get().isSortAsc ? R.drawable.glyphicons_476_sort_attributes :
                    R.drawable.glyphicons_477_sort_attributes_alt);
        }

        String order = getString(AppState.get().isSortAsc ? R.string.ascending : R.string.descending);
        // The mark alone says what it opens, so the field being sorted on is left to it.
        sortBy.setContentDescription(getString(R.string.cd_sort_results) + " " + getString(
                AppDB.SORT_BY.getByID(AppState.get().sortBy).getResName()) + ", " + order);

        populate();

    }

    @Subscribe public void onShowTag(OpenTagMessage msg) {
        if (searchEditText != null) {
            searchEditText.setText("@tags " + msg.getTagName());
        }
        searchAndOrderAsync();

    }

    @Override public List<FileMeta> prepareDataInBackground() {
        LOG.d("SeachFragment2", "prepareDataInBackground");
        String txt = searchEditText.getText()
                                   .toString()
                                   .trim();
        countTitles = 0;
        if (Arrays.asList(AppState.MODE_GRID, AppState.MODE_COVERS, AppState.MODE_LIST, AppState.MODE_LIST_COMPACT)
                  .contains(AppState.get().libraryMode)) {

            if (!prevText.contains(txt)) {
                prevText.push(txt);
            }
            if (TxtUtils.isEmpty(txt)) {
                prevText.clear();
            }

            boolean isSearchOnlyEmpy = txt.contains(NO_SERIES);
            if (isSearchOnlyEmpy) {
                txt = txt.replace(NO_SERIES, "");
            }

            List<FileMeta> searchBy = AppDB.get()
                                           .searchBy(txt, SORT_BY.getByID(AppState.get().sortBy),
                                                   AppState.get().isSortAsc);

            ExtUtils.removeReadBooks(searchBy);
            ExtUtils.removeNotFound(searchBy);

            List<String> result = new ArrayList<String>();
            boolean byGenre = txt.startsWith(SEARCH_IN.GENRE.getDotPrefix());
            boolean byAuthor = txt.startsWith(SEARCH_IN.AUTHOR.getDotPrefix());
            if (!txt.contains("::") && (byGenre || byAuthor)) {
                if (isSearchOnlyEmpy) {
                    Iterator<FileMeta> iterator = searchBy.iterator();
                    while (iterator.hasNext()) {
                        if (TxtUtils.isNotEmpty(iterator.next()
                                                        .getSequence())) {
                            iterator.remove();
                        }
                    }
                    return searchBy;
                }

                boolean hasEmpySeries = false;
                for (FileMeta it : searchBy) {
                    String sequence = it.getSequence();
                    TxtUtils.addFilteredGenreSeries(sequence, result, true);
                    if (!hasEmpySeries && TxtUtils.isEmpty(sequence)) {
                        hasEmpySeries = true;
                    }
                }

                Collections.sort(result, String.CASE_INSENSITIVE_ORDER);
                Collections.reverse(result);

                String genreName = txt.replace(byGenre ? "@genre " : "@author ", "");
                for (String it : result) {
                    FileMeta fm = new FileMeta();
                    fm.setCusType(FileMetaAdapter.DISPALY_TYPE_SERIES);
                    fm.setSequence(it);
                    searchBy.add(0, fm);
                }
                if (hasEmpySeries && !result.isEmpty()) {
                    FileMeta fm = new FileMeta();
                    fm.setCusType(FileMetaAdapter.DISPALY_TYPE_SERIES);
                    fm.setSequence(genreName + NO_SERIES);
                    searchBy.add(result.size(), fm);
                }
            }

            if (//
                    AppState.get().sortBy == SORT_BY.PATH.getIndex() ||//
                            AppState.get().sortBy == SORT_BY.LANGUAGE.getIndex() ||//
                            AppState.get().sortBy == SORT_BY.PUBLICATION_YEAR.getIndex() || AppState.get().sortBy == SORT_BY.SERIES.getIndex() || AppState.get().sortBy == SORT_BY.PUBLISHER.getIndex()) {//

                List<FileMeta> res = new ArrayList<FileMeta>();
                String last = null;

                String extDir = Environment.getExternalStorageDirectory()
                                           .getPath();

                int count = 0;
                FileMeta fm = null;

                ///

                for (FileMeta it : searchBy) {
                    String parentName = "";
                    if (AppState.get().sortBy == SORT_BY.PUBLISHER.getIndex()) {
                        parentName = "" + it.getPublisher();
                    } else if (AppState.get().sortBy == SORT_BY.SERIES.getIndex()) {
                        parentName = "" + TxtUtils.nullToEmpty(it.getSequence());
                        parentName = parentName.replace(",", "");
                        if (parentName.isEmpty()) {
                            parentName = "---";
                        }
                    } else if (AppState.get().sortBy == SORT_BY.PUBLICATION_YEAR.getIndex()) {
                        parentName = it.getYear() == null ? NO_DATE : "" + it.getYear();
                    } else if (AppState.get().sortBy == SORT_BY.PATH.getIndex()) {
                        parentName = it.getParentPath();
                        if (parentName != null) {
                            parentName = parentName.replace(extDir, "");
                        }
                    } else if (AppState.get().sortBy == SORT_BY.LANGUAGE.getIndex()) {
                        String lang = it.getLang();
                        if (TxtUtils.isEmpty(lang)) {
                            parentName = "---";
                        } else {
                            parentName = DialogTranslateFromTo.getLanuageByCode(lang);
                        }
                    }
                    count++;
                    if (parentName != null && !parentName.equals(last)) {
                        if (fm != null) {
                            fm.setTitle(fm.getTitle() + " (" + count + ")");
                        }
                        fm = new FileMeta();
                        fm.setCusType(FileMetaAdapter.DISPALY_TYPE_LAYOUT_TITLE_DIVIDER);
                        fm.setTitle(parentName);
                        count = 0;
                        last = parentName;
                        res.add(fm);
                        countTitles++;
                    }
                    res.add(it);
                }
                if (fm != null) {
                    fm.setTitle(fm.getTitle() + " (" + (count + 1) + ")");
                }
                searchBy = res;
            }

            return searchBy;
        } else {
            return null;
        }
    }

    public void toastState(String command, boolean state) {
        Toast.makeText(getContext(), command + " [" + (state ? "ON" : "OFF") + "]", Toast.LENGTH_LONG)
             .show();
    }

    @Override public void populateDataInUI(List<FileMeta> items) {
        cacheItems = items;
        handler.removeCallbacks(sortAndSeach);

        String txt = searchEditText.getText()
                                   .toString()
                                   .trim();
        setSearchHint(R.string.library);

        //if(AppsConfig.IS_LOG){
        //setSearchHint(Apps.getApplicationName(getContext()));
        //}

        if (CMD_KEYCODE.equals(txt)) {
            new KeyCodeDialog(getActivity(), null);
            searchEditText.setText("");
        }
        if (CMD_MARGIN.equals(txt)) {
            SwipeRefreshLayout layout = getActivity().findViewById(R.id.swipeRefreshLayout);
            final FrameLayout.LayoutParams layoutParams = (FrameLayout.LayoutParams) layout.getLayoutParams();
            layoutParams.rightMargin = Dips.screenWidth() / 4;
            layout.setLayoutParams(layoutParams);
            searchEditText.setText("");
        }

        if (CMD_EDIT_AUTO_COMPLETE.equals(txt)) {
            searchEditText.setText("");
            showAutoCompleteDialog();
        }

        if (TxtUtils.isEmpty(txt)) {
            cleanFilter.setVisibility(View.GONE);
        } else {
            cleanFilter.setVisibility(View.VISIBLE);
        }

        if (Arrays.asList(AppState.MODE_GRID, AppState.MODE_COVERS, AppState.MODE_LIST, AppState.MODE_LIST_COMPACT)
                  .contains(AppState.get().libraryMode)) {
            AppState.get().previousLibraryMode = AppState.get().libraryMode;
            searchEditText.setEnabled(true);
            sortBy.setEnabled(true);
            sortBy.setVisibility(View.VISIBLE);

            searchAdapter.clearItems();
            searchAdapter.getItemsList()
                         .addAll(items);
            searchAdapter.notifyDataSetChanged();
            handler.postDelayed(new Runnable() {

                @Override public void run() {
                    searchAdapter.notifyDataSetChanged();

                }
            }, 1000);

            // recyclerView.scrollToPosition(0);

        } else {
            prevLibModeAuthors = AppState.get().libraryMode;
            searchEditText.setEnabled(false);
            sortBy.setEnabled(false);
            sortBy.setVisibility(View.INVISIBLE);

            String empty = "";
            if (AppState.get().libraryMode == AppState.MODE_AUTHORS) {
                setSearchHint(R.string.author);
                empty = EMPTY_ID + getString(R.string.no_author);
            } else if (AppState.get().libraryMode == AppState.MODE_SERIES) {
                setSearchHint(R.string.serie);
                empty = EMPTY_ID + getString(R.string.no_serie);
            } else if (AppState.get().libraryMode == AppState.MODE_GENRE) {
                setSearchHint(R.string.genre);
                empty = EMPTY_ID + getString(R.string.no_genre);
            } else if (AppState.get().libraryMode == AppState.MODE_KEYWORDS) {
                setSearchHint(R.string.keywords);
                empty = EMPTY_ID + getString(R.string.no_keywords);
            } else if (AppState.get().libraryMode == AppState.MODE_USER_TAGS) {
                setSearchHint(R.string.my_tags);
                empty = EMPTY_ID + getActivity().getString(R.string.no_tag);
            } else if (AppState.get().libraryMode == AppState.MODE_LANGUAGES) {
                setSearchHint(R.string.language);
                empty = EMPTY_ID + getActivity().getString(R.string.no_language);
            } else if (AppState.get().libraryMode == AppState.MODE_PUBLICATION_DATE) {
                setSearchHint(R.string.publication_date);
                empty = EMPTY_ID + getActivity().getString(R.string.no_date);
            } else if (AppState.get().libraryMode == AppState.MODE_PUBLISHER) {
                setSearchHint(R.string.publisher);
                empty = EMPTY_ID + getActivity().getString(R.string.empy);
            }

            authorsAdapter.clearItems();
            List<String> list = AppDB.get()
                                     .getAll(SEARCH_IN.getByMode(AppState.get().libraryMode));
            if (AppState.get().libraryMode == AppState.MODE_LANGUAGES) {
                List<String> res = new ArrayList<String>();
                String prev = null;
                for (String ln : list) {
                    if (TxtUtils.isEmpty(ln)) {
                        ln = "";
                    } else if (ln.length() > 2) {
                        ln = ln.substring(0, 2);
                    }

                    String full = DialogTranslateFromTo.getLanuageByCode(ln);
                    String lnLow = ln.toLowerCase(Locale.US);

                    if (!lnLow.equals(prev)) {
                        prev = lnLow;
                        res.add(full + " (" + lnLow + ")");
                    }
                }
                list = res;

            }
            if (AppState.get().libraryMode == AppState.MODE_PUBLICATION_DATE) {
                Collections.reverse(list);
            }

            list.add(0, empty);
            authorsAdapter.getItemsList()
                          .addAll(list);
            authorsAdapter.notifyDataSetChanged();

            recyclerView.scrollToPosition(rememberPos);

        }

        showBookCount();

    }

    private void setupMultiSelectBehavior() {
        final Runnable updateBar = new Runnable() {
            @Override public void run() {
                if (editorialMultiSelectBar == null) return;
                boolean active = searchAdapter.isMultiSelectMode();
                editorialMultiSelectBar.setVisibility(active ? View.VISIBLE : View.GONE);
                if (editorialSearchTopRow != null) {
                    editorialSearchTopRow.setVisibility(active ? View.GONE : View.VISIBLE);
                }
                if (editorialFilterStrip != null) {
                    editorialFilterStrip.setVisibility(active ? View.GONE : View.VISIBLE);
                }
                if (multiSelectCountText != null) {
                    multiSelectCountText.setText(searchAdapter.getSelectedPaths().size() + " selected");
                }
            }
        };

        searchAdapter.setOnItemLongClickListener(new com.foobnix.android.utils.ResultResponse<FileMeta>() {
            @Override public boolean onResultRecive(FileMeta meta) {
                if (meta != null && TxtUtils.isNotEmpty(meta.getPath())) {
                    if (!searchAdapter.isMultiSelectMode()) {
                        searchAdapter.setMultiSelectMode(true, updateBar);
                    }
                    searchAdapter.toggleSelectedPath(meta.getPath());
                    updateBar.run();
                }
                return true;
            }
        });

        if (multiSelectClose != null) {
            multiSelectClose.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    searchAdapter.setMultiSelectMode(false, updateBar);
                    updateBar.run();
                }
            });
        }
        if (multiSelectAll != null) {
            multiSelectAll.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    searchAdapter.selectAllBooks();
                    updateBar.run();
                }
            });
        }
        if (multiSelectStar != null) {
            multiSelectStar.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    for (String path : searchAdapter.getSelectedPaths()) {
                        FileMeta m = AppDB.get().load(path);
                        if (m != null) {
                            boolean star = m.getIsStar() == null || !m.getIsStar();
                            m.setIsStar(star);
                            m.setIsStarTime(System.currentTimeMillis());
                            AppDB.get().update(m);
                        }
                    }
                    searchAdapter.setMultiSelectMode(false, updateBar);
                    updateBar.run();
                    searchAndOrderAsync();
                }
            });
        }
        if (multiSelectTag != null) {
            multiSelectTag.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    java.util.Iterator<String> it = searchAdapter.getSelectedPaths().iterator();
                    if (it.hasNext() && getActivity() != null) {
                        com.foobnix.pdf.info.view.Dialogs.showTagsDialog(
                                getActivity(), new java.io.File(it.next()), false, new Runnable() {
                                    @Override public void run() {
                                        com.foobnix.model.Tags2.updateTagsDB();
                                        searchAndOrderAsync();
                                    }
                                });
                    }
                }
            });
        }
        if (multiSelectDelete != null) {
            multiSelectDelete.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    if (searchAdapter.getSelectedPaths().isEmpty() || getActivity() == null) return;
                    AlertDialogs.showOkDialog(getActivity(), getString(R.string.do_you_want_to_delete_this_file_1), new Runnable() {
                        @Override public void run() {
                            for (String p : new ArrayList<String>(searchAdapter.getSelectedPaths())) {
                                FileMeta m = AppDB.get().load(p);
                                if (m != null) {
                                    AppDB.get().delete(m);
                                }
                            }
                            searchAdapter.setMultiSelectMode(false, updateBar);
                            updateBar.run();
                            searchAndOrderAsync();
                        }
                    });
                }
            });
        }
    }

    private void showEditorialOverflowPopup(final View anchor) {
        if (getActivity() == null) return;
        MyPopupMenu menu = new MyPopupMenu(getActivity(), anchor);
        menu.getMenu().add(R.string.select).setOnMenuItemClickListener(new OnMenuItemClickListener() {
            @Override public boolean onMenuItemClick(MenuItem item) {
                searchAdapter.setMultiSelectMode(true, new Runnable() {
                    @Override public void run() {
                        if (multiSelectCountText != null) {
                            multiSelectCountText.setText(searchAdapter.getSelectedPaths().size() + " selected");
                        }
                    }
                });
                if (editorialMultiSelectBar != null) editorialMultiSelectBar.setVisibility(View.VISIBLE);
                if (editorialSearchTopRow != null) editorialSearchTopRow.setVisibility(View.GONE);
                if (editorialFilterStrip != null) editorialFilterStrip.setVisibility(View.GONE);
                if (multiSelectCountText != null) multiSelectCountText.setText("0 selected");
                return false;
            }
        });
        menu.getMenu().add(R.string.update_library).setOnMenuItemClickListener(new OnMenuItemClickListener() {
            @Override public boolean onMenuItemClick(MenuItem item) {
                if (onRefresh != null) onRefresh.performClick();
                return false;
            }
        });
        menu.getMenu().add(R.string.cd_view_menu).setOnMenuItemClickListener(new OnMenuItemClickListener() {
            @Override public boolean onMenuItemClick(MenuItem item) {
                popupMenu(onGridlList);
                return false;
            }
        });
        menu.show();
    }

    private void showEditorialTagFilterSheet() {
        if (getActivity() == null) return;
        final android.app.Dialog sheet = new android.app.Dialog(getActivity());
        sheet.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);

        LinearLayout root = new LinearLayout(getActivity());
        root.setOrientation(LinearLayout.VERTICAL);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(Color.WHITE);
        float r = Dips.dpToPx(24);
        bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        root.setBackground(bg);
        root.setPadding(Dips.dpToPx(20), Dips.dpToPx(12), Dips.dpToPx(20), Dips.dpToPx(24));

        // Drag handle
        View handle = new View(getActivity());
        android.graphics.drawable.GradientDrawable hBg = new android.graphics.drawable.GradientDrawable();
        hBg.setColor(Color.parseColor("#DCD6D8"));
        hBg.setCornerRadius(Dips.dpToPx(3));
        handle.setBackground(hBg);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(Dips.dpToPx(38), Dips.dpToPx(4));
        hLp.gravity = android.view.Gravity.CENTER_HORIZONTAL;
        hLp.bottomMargin = Dips.dpToPx(16);
        root.addView(handle, hLp);

        // Header: "Filter by tag" + "Clear"
        LinearLayout header = new LinearLayout(getActivity());
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView title = new TextView(getActivity());
        title.setText(R.string.editorial_tag_sheet_title);
        title.setTypeface(android.graphics.Typeface.SERIF, android.graphics.Typeface.NORMAL);
        title.setTextSize(19);
        title.setTextColor(Color.parseColor("#2A2728"));
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView clearBtn = new TextView(getActivity());
        clearBtn.setText(R.string.tts_clear);
        clearBtn.setTypeface(android.graphics.Typeface.SERIF, android.graphics.Typeface.NORMAL);
        clearBtn.setTextSize(14);
        clearBtn.setTextColor(TintUtil.color);
        clearBtn.setPadding(Dips.dpToPx(8), Dips.dpToPx(4), Dips.dpToPx(4), Dips.dpToPx(4));
        clearBtn.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                searchEditText.setText("");
                AppState.get().libraryMode = AppState.MODE_GRID;
                onGridList();
                searchAndOrderAsync();
                sheet.dismiss();
            }
        });
        header.addView(clearBtn);
        root.addView(header);

        List<String> tags = com.foobnix.model.Tags2.getAllTags();
        List<String> dbTags = AppDB.get().getAll(SEARCH_IN.TAGS);
        java.util.Set<String> merged = new java.util.TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        if (tags != null) merged.addAll(tags);
        if (dbTags != null) {
            for (String t : dbTags) {
                if (TxtUtils.isNotEmpty(t)) merged.add(t.trim());
            }
        }

        if (merged.isEmpty()) {
            TextView empty = new TextView(getActivity());
            empty.setText(R.string.editorial_tag_sheet_empty);
            empty.setTypeface(android.graphics.Typeface.SERIF, android.graphics.Typeface.NORMAL);
            empty.setTextColor(Color.parseColor("#8A8385"));
            empty.setTextSize(15);
            empty.setGravity(android.view.Gravity.CENTER);
            empty.setPadding(0, Dips.dpToPx(28), 0, Dips.dpToPx(24));
            root.addView(empty);
        } else {
            LinearLayout chipCol = new LinearLayout(getActivity());
            chipCol.setOrientation(LinearLayout.VERTICAL);
            chipCol.setPadding(0, Dips.dpToPx(14), 0, Dips.dpToPx(12));
            for (final String tag : merged) {
                TextView row = new TextView(getActivity());
                row.setText("# " + tag);
                row.setTypeface(android.graphics.Typeface.SERIF, android.graphics.Typeface.NORMAL);
                row.setTextColor(Color.parseColor("#2A2728"));
                row.setTextSize(15.5f);
                row.setPadding(Dips.dpToPx(12), Dips.dpToPx(10), Dips.dpToPx(12), Dips.dpToPx(10));
                row.setOnClickListener(new OnClickListener() {
                    @Override public void onClick(View v) {
                        searchEditText.setText("@tags " + tag);
                        searchAndOrderAsync();
                        sheet.dismiss();
                    }
                });
                chipCol.addView(row);
            }
            root.addView(chipCol);
        }

        TextView newTagBtn = new TextView(getActivity());
        newTagBtn.setText(R.string.editorial_tag_sheet_new);
        newTagBtn.setTypeface(android.graphics.Typeface.SERIF, android.graphics.Typeface.NORMAL);
        newTagBtn.setTextColor(Color.parseColor("#555052"));
        newTagBtn.setTextSize(14.5f);
        newTagBtn.setPadding(0, Dips.dpToPx(8), 0, Dips.dpToPx(4));
        newTagBtn.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                sheet.dismiss();
                final android.widget.EditText input = new android.widget.EditText(getActivity());
                input.setHint(R.string.my_tags);
                new AlertDialog.Builder(getActivity())
                        .setTitle(R.string.create_tag)
                        .setView(input)
                        .setPositiveButton(R.string.add, new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) {
                                String name = input.getText().toString().trim();
                                if (TxtUtils.isNotEmpty(name)) {
                                    com.foobnix.model.Tags2.createTag(name);
                                }
                            }
                        })
                        .setNegativeButton(R.string.cancel, null)
                        .show();
            }
        });
        root.addView(newTagBtn);

        sheet.setContentView(root);
        if (sheet.getWindow() != null) {
            sheet.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            sheet.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            sheet.getWindow().setGravity(android.view.Gravity.BOTTOM);
            sheet.getWindow().setDimAmount(0.38f);
        }
        sheet.show();
    }

    private void sortByPopup(final View view) {
        if (getActivity() != null && AppState.get().appTheme == AppState.THEME_LIGHT) {
            final android.widget.PopupWindow pw = new android.widget.PopupWindow(getActivity());
            LinearLayout card = new LinearLayout(getActivity());
            card.setOrientation(LinearLayout.VERTICAL);
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setColor(Color.parseColor("#FAF7F7"));
            bg.setCornerRadius(Dips.dpToPx(14));
            bg.setStroke(Dips.dpToPx(1), Color.parseColor("#E6DFE1"));
            card.setBackground(bg);
            card.setElevation(Dips.dpToPx(8));
            card.setPadding(0, Dips.dpToPx(6), 0, Dips.dpToPx(6));

            Object[][] opts = new Object[][]{
                    {getString(R.string.editorial_sort_title_az), SORT_BY.TITLE.getIndex(), true},
                    {getString(R.string.editorial_sort_title_za), SORT_BY.TITLE.getIndex(), false},
                    {getString(R.string.editorial_sort_recently_opened), SORT_BY.RECENT_TIME.getIndex(), false},
                    {getString(R.string.editorial_sort_recently_added), SORT_BY.DATA.getIndex(), false}
            };
            for (final Object[] opt : opts) {
                final String label = (String) opt[0];
                final int sortIdx = (Integer) opt[1];
                final boolean asc = (Boolean) opt[2];
                boolean isSel = (AppState.get().sortBy == sortIdx)
                        && (sortIdx != SORT_BY.TITLE.getIndex() || AppState.get().isSortAsc == asc);

                LinearLayout row = new LinearLayout(getActivity());
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(android.view.Gravity.CENTER_VERTICAL);
                row.setPadding(Dips.dpToPx(18), Dips.dpToPx(12), Dips.dpToPx(18), Dips.dpToPx(12));

                TextView tv = new TextView(getActivity());
                tv.setText(label);
                tv.setTypeface(android.graphics.Typeface.SERIF, android.graphics.Typeface.NORMAL);
                tv.setTextSize(15.5f);
                tv.setTextColor(Color.parseColor("#2A2728"));
                row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                if (isSel) {
                    ImageView chk = new ImageView(getActivity());
                    chk.setImageResource(R.drawable.glyphicons_739_check);
                    TintUtil.setTintImageNoAlpha(chk, Color.parseColor("#2A2728"));
                    LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(Dips.dpToPx(18), Dips.dpToPx(18));
                    clp.leftMargin = Dips.dpToPx(16);
                    row.addView(chk, clp);
                }

                row.setOnClickListener(new OnClickListener() {
                    @Override public void onClick(View v) {
                        AppState.get().sortBy = sortIdx;
                        AppState.get().isSortAsc = asc;
                        pw.dismiss();
                        searchAndOrderAsync();
                    }
                });
                card.addView(row);
            }

            pw.setContentView(card);
            pw.setWidth(Dips.dpToPx(220));
            pw.setHeight(ViewGroup.LayoutParams.WRAP_CONTENT);
            pw.setFocusable(true);
            pw.setOutsideTouchable(true);
            pw.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            pw.setElevation(Dips.dpToPx(8));
            pw.showAsDropDown(view, -Dips.dpToPx(160), Dips.dpToPx(4));
            return;
        }

        MyPopupMenu popup = new MyPopupMenu(getActivity(), view);
        for (final SORT_BY sortBy : SORT_BY.values()) {
            popup.getMenu()
                 .add(sortBy.getResName())
                 .setIconSmall(AppState.get().sortBy == sortBy.getIndex() ? TintUtil.SORT_CURRENT_ICON : 0)
                 .setOnMenuItemClickListener(new OnMenuItemClickListener() {

                     @Override public boolean onMenuItemClick(MenuItem item) {
                         AppState.get().sortBy = sortBy.getIndex();
                         searchAndOrderAsync();
                         return false;
                     }
                 });
        }
        popup.show();
    }

    public void popupMenuTest() {
        popupMenu(onGridlList);
    }

    private void popupMenu(final ImageView onGridList) {
        MyPopupMenu p = new MyPopupMenu(getActivity(), onGridList);
        PopupHelper.addPROIcon(p, getActivity());
        List<Integer> names = Arrays.asList(R.string.list, //
                R.string.compact, //
                R.string.grid, //
                R.string.cover, //
                R.string.author, //
                R.string.genre, //
                R.string.serie, //
                R.string.keywords, //
                R.string.language, //
                R.string.my_tags, R.string.publisher, R.string.publication_date//
                                           );

        final List<Integer> icons = Arrays.asList(R.drawable.my_glyphicons_114_paragraph_justify, //
                R.drawable.my_glyphicons_114_justify_compact, //
                R.drawable.glyphicons_157_thumbnails, //
                R.drawable.glyphicons_158_thumbnails_small, //
                R.drawable.glyphicons_4_user, //
                R.drawable.glyphicons_66_tag, //
                R.drawable.glyphicons_115_list, //
                R.drawable.glyphicons_67_tags, //
                R.drawable.glyphicons_417_globe, //
                R.drawable.glyphicons_67_tags, R.drawable.glyphicons_451_hand_like,
                R.drawable.glyphicons_589_book_open);
        final List<Integer> actions = Arrays.asList(AppState.MODE_LIST, AppState.MODE_LIST_COMPACT, //
                AppState.MODE_GRID, //
                AppState.MODE_COVERS, //
                AppState.MODE_AUTHORS, //
                AppState.MODE_GENRE, //
                AppState.MODE_SERIES, //
                AppState.MODE_KEYWORDS, //
                AppState.MODE_LANGUAGES, //
                AppState.MODE_USER_TAGS, AppState.MODE_PUBLISHER, AppState.MODE_PUBLICATION_DATE); //

        for (int i = 0; i < names.size(); i++) {
            final int index = i;
            p.getMenu()
             .add(names.get(i))
             .setIcon(icons.get(i))
             .setOnMenuItemClickListener(new OnMenuItemClickListener() {

                 @Override public boolean onMenuItemClick(MenuItem item) {
                     AppState.get().libraryMode = actions.get(index);
                     onGridList.setImageResource(icons.get(index));
                     onGridList.setContentDescription(
                             getString(R.string.cd_view_menu) + " " + getString(names.get(index)));

                     if (Arrays.asList(AppState.MODE_PUBLICATION_DATE, AppState.MODE_PUBLISHER, AppState.MODE_AUTHORS,
                                       AppState.MODE_SERIES, AppState.MODE_GENRE, AppState.MODE_USER_TAGS, AppState.MODE_KEYWORDS,
                                       AppState.MODE_LANGUAGES)
                               .contains(AppState.get().libraryMode)) {
                         searchEditText.setText("");
                     }

                     onGridList();
                     searchAndOrderAsync();
                     return false;
                 }
             });
        }

        p.show();
        return;

    }

    @Override public void onDoubleClick() {
        if (isOnTop) {
            recyclerView.scrollToPosition(rememberPos);
        } else {
            rememberPos =
                    ((LinearLayoutManager) recyclerView.getLayoutManager()).findLastCompletelyVisibleItemPosition();
            recyclerView.scrollToPosition(0);
        }
        isOnTop = !isOnTop;
    }

    public void showBookCount() {
        int total = (recyclerView != null && recyclerView.getAdapter() != null)
                ? (recyclerView.getAdapter().getItemCount() - countTitles)
                : 0;
        countBooks.setText("" + Math.max(0, total));
        boolean isLightEditorial = AppState.get().appTheme == AppState.THEME_LIGHT && SlidingTabLayout.isFloating();
        if (isLightEditorial) {
            countBooks.setVisibility(View.GONE);
        }
        if (editorialEmptyLibraryState != null) {
            boolean showEmpty = total <= 0
                    && !BooksService.isRunning
                    && (searchEditText == null || TxtUtils.isEmpty(searchEditText.getText().toString()));
            editorialEmptyLibraryState.setVisibility(showEmpty ? View.VISIBLE : View.GONE);
        }
    }

    @Override public boolean isBackPressed() {
        if (recyclerView == null) {
            return false;
        }
        if (recyclerView.getAdapter() instanceof FileMetaAdapter) {
            String searchText = searchEditText.getText()
                                              .toString();
            if (TxtUtils.isEmpty(searchText)) {
                return false;
            }

            if (searchText.startsWith("@")) {
                try {
                    prevText.pop();

                    String pop = prevText.pop();
                    LOG.d("pop", pop);
                    if (TxtUtils.isNotEmpty(pop)) {
                        searchEditText.setText(pop);
                        searchAndOrderAsync();
                        return true;
                    }

                } catch (EmptyStackException e) {
                    LOG.e(e);
                }
            }

            searchEditText.setText("");
            if (prevLibModeAuthors == NONE) {
                prevLibModeAuthors = AppState.get().previousLibraryMode;
            }
            AppState.get().libraryMode = prevLibModeAuthors;
            onGridList();
            searchAndOrderAsync();
            return true;

        } else {
            AppState.get().libraryMode = AppState.get().previousLibraryMode;
            onGridList();
            searchAndOrderAsync();
            return true;
        }
    }

    @Override public void notifyFragment() {
        LOG.d("SeachFragment2", "notifyFragment");
        if (searchAdapter != null) {
            searchAdapter.notifyDataSetChanged();
        }
        if (!BooksService.isRunning) {
            onRefresh.setActivated(!BooksService.isRunning);
            setSearchHint(R.string.library);

//            if(AppsConfig.IS_LOG){
//                setSearchHint(Apps.getApplicationName(getContext()));
//            }

        }
    }

    @Override public void resetFragment() {
        LOG.d("SeachFragment2", "resetFragment");
        if (handler != null) {
            handler.postDelayed(new Runnable() {
                @Override public void run() {
                    onGridList();
                    searchAndOrderAsync();
                }
            }, 150);
        }
    }

    @Override public void onDestroy() {
        super.onDestroy();
        LOG.d("SearchFragment2 onDestroy");
        LocalBroadcastManager.getInstance(getActivity())
                             .unregisterReceiver(broadcastReceiver);
        cacheItems = null;

    }
}
