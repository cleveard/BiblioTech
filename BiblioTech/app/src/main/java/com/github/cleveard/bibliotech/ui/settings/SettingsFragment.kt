package com.github.cleveard.bibliotech.ui.settings

import android.app.Application
import android.content.Context
import android.content.res.TypedArray
import android.os.Bundle
import android.util.AttributeSet
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.NumberPicker
import android.widget.TextView
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.AndroidViewModel
import androidx.preference.DialogPreference
import androidx.preference.Preference
import androidx.preference.PreferenceDialogFragmentCompat
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.size
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.cleveard.bibliotech.AuthHelper
import com.github.cleveard.bibliotech.R
import com.github.cleveard.bibliotech.booksource.BookSource
import com.github.cleveard.bibliotech.booksource.BookSourceManager
import com.github.cleveard.bibliotech.booksource.gb.GoogleBookLookup
import com.github.cleveard.bibliotech.booksource.ol.OpenLibraryBookLookup
import com.github.cleveard.bibliotech.db.BookDatabase
import com.github.cleveard.bibliotech.db.BookRepository
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.util.*
import kotlin.text.isNullOrEmpty

class SettingsFragment : PreferenceFragmentCompat() {
    internal class SettingsViewModel(app: Application): AndroidViewModel(app) {
        val lookup: BookSourceManager = BookSourceManager(app)
    }
    private val viewModel: SettingsViewModel by activityViewModels<SettingsViewModel>()

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.settings, rootKey)
        findPreference<NumberPickerPreference>(BookDatabase.UNDO_LEVEL_KEY)?.let { undoLevels ->
            undoLevels.maxValue = BookDatabase.UNDO_LEVEL_MIN
            undoLevels.maxValue = BookDatabase.UNDO_LEVEL_MAX
            undoLevels.initialValue = BookDatabase.db.getUndoRedoDao().maxUndoLevels
            undoLevels.summaryString = requireContext().resources.getString(R.string.undo_level_summary)
        }
        findPreference<ButtonPreference>(BookDatabase.UNDO_CLEAR_KEY)?.let { undoClear ->
            undoClear.askOk = requireContext().resources.getString(R.string.can_clear_undo)
            undoClear.summaryString = requireContext().resources.getString(R.string.undo_clear_summary)
            undoClear.onClickOK = {
                MainScope().launch {
                    BookRepository.repo.clearUndo()
                }
            }
        }


        findPreference<BookSourceListPreference>(BOOK_SOURCE_ORDER)?.let { order ->
            orderSources(with(order) { order.items.namesToIds() } )
        }
        showLoggedIn(GOOGLE_BOOKS_GROUP, GoogleBookLookup.kSourceId)
        findPreference<Preference>(GOOGLE_BOOKS_LOGIN)?.let { login ->
            login.setOnPreferenceClickListener {
                MainScope().launch {
                    viewModel.lookup[GoogleBookLookup.kSourceId]?.auth?.login(requireActivity() as AuthHelper)
                    showLoggedIn(GOOGLE_BOOKS_GROUP, GoogleBookLookup.kSourceId)
                }
                true
            }
        }
        findPreference<ButtonPreference>(GOOGLE_BOOKS_LOGOUT)?.let { logout ->
            logout.askOk = requireContext().resources.getString(R.string.login_message_google_books)
            logout.onClickOK = {
                MainScope().launch {
                    viewModel.lookup[GoogleBookLookup.kSourceId]?.auth?.logout(requireActivity() as AuthHelper, false)
                    showLoggedIn(GOOGLE_BOOKS_GROUP, GoogleBookLookup.kSourceId)
                }
            }
        }
        findPreference<ButtonPreference>(GOOGLE_BOOKS_REVOKE)?.let { logout ->
            logout.askOk = requireContext().resources.getString(R.string.login_message_google_books)
            logout.onClickOK = {
                MainScope().launch {
                    viewModel.lookup[GoogleBookLookup.kSourceId]?.auth?.logout(requireActivity() as AuthHelper, true)
                    showLoggedIn(GOOGLE_BOOKS_GROUP, GoogleBookLookup.kSourceId)
                }
            }
        }
        showLoggedIn(OPEN_LIBRARY_GROUP, OpenLibraryBookLookup.kSourceId)
        findPreference<Preference>(OPEN_LIBRARY_LOGIN)?.let { login ->
            login.setOnPreferenceClickListener {
                MainScope().launch {
                    viewModel.lookup[OpenLibraryBookLookup.kSourceId]?.auth?.login(requireActivity() as AuthHelper)
                    showLoggedIn(OPEN_LIBRARY_GROUP, OpenLibraryBookLookup.kSourceId)
                }
                true
            }
        }
        findPreference<ButtonPreference>(OPEN_LIBRARY_LOGOUT)?.let { logout ->
            logout.askOk = requireContext().resources.getString(R.string.login_message_open_library)
            logout.onClickOK = {
                MainScope().launch {
                    viewModel.lookup[OpenLibraryBookLookup.kSourceId]?.auth?.logout(requireActivity() as AuthHelper, false)
                    showLoggedIn(OPEN_LIBRARY_GROUP, OpenLibraryBookLookup.kSourceId)
                }
            }
        }
        findPreference<ButtonPreference>(OPEN_LIBRARY_REVOKE)?.let { logout ->
            logout.askOk = requireContext().resources.getString(R.string.login_message_open_library)
            logout.onClickOK = {
                MainScope().launch {
                    viewModel.lookup[OpenLibraryBookLookup.kSourceId]?.auth?.logout(requireActivity() as AuthHelper, true)
                    showLoggedIn(OPEN_LIBRARY_GROUP, OpenLibraryBookLookup.kSourceId)
                }
            }
        }
    }

    override fun onDisplayPreferenceDialog(preference: Preference) {
        when (preference.key) {
            BookDatabase.UNDO_LEVEL_KEY -> {
                if (parentFragmentManager.findFragmentByTag(BookDatabase.UNDO_LEVEL_KEY) == null) {
                    preference as NumberPickerPreference
                    val dialog = NumberPickerPreferenceDialog.newInstance(
                        preference.key,
                        preference.initialValue, preference.minValue, preference.maxValue
                    )
                    // It appears that PreferenceFragmentCompat requires target fragment to be set
                    @Suppress("DEPRECATION")
                    dialog.setTargetFragment(this, 0)
                    dialog.show(parentFragmentManager, BookDatabase.UNDO_LEVEL_KEY)
                }
            }
            BookDatabase.UNDO_CLEAR_KEY,
            GOOGLE_BOOKS_REVOKE,
            GOOGLE_BOOKS_LOGOUT,
            OPEN_LIBRARY_LOGOUT,
            OPEN_LIBRARY_REVOKE-> {
                if (parentFragmentManager.findFragmentByTag(BookDatabase.UNDO_CLEAR_KEY) == null) {
                    preference as ButtonPreference
                    val dialog = ButtonPreferenceDialog.newInstance(
                        preference.key,
                        preference.askOk
                    )
                    // It appears that PreferenceFragmentCompat requires target fragment to be set
                    @Suppress("DEPRECATION")
                    dialog.setTargetFragment(this, 0)
                    dialog.show(parentFragmentManager, BookDatabase.UNDO_CLEAR_KEY)
                }
            }
            BOOK_SOURCE_ORDER -> {
                if (parentFragmentManager.findFragmentByTag(BOOK_SOURCE_ORDER) == null) {
                    preference as BookSourceListPreference
                    val dialog = OrderableListPreferenceDialogFragment.newInstance(
                        preference.key
                    )
                    // It appears that PreferenceFragmentCompat requires target fragment to be set
                    @Suppress("DEPRECATION")
                    dialog.setTargetFragment(this, 0)
                    dialog.show(parentFragmentManager, BookDatabase.UNDO_LEVEL_KEY)
                }
            }
            else -> super.onDisplayPreferenceDialog(preference)
        }
    }

    fun orderSources(order: List<String>?) {
        val list = if (order.isNullOrEmpty())
            BookSourceManager.sources.map { it.sourceId }
        else
            order
        findPreference<PreferenceGroup>(GOOGLE_BOOKS_GROUP)?.let { group ->
            group.order = ORDER_START + list.indexOfFirst { it == GoogleBookLookup.kSourceId }
        }
        findPreference<PreferenceGroup>(OPEN_LIBRARY_GROUP)?.let { group ->
            group.order = ORDER_START + list.indexOfFirst { it == OpenLibraryBookLookup.kSourceId }
        }
        findPreference<PreferenceGroup>(ACCOUNTS)?.let { group ->
            val list = mutableListOf<Preference>().apply {
                for (i in 0 until group.size)
                    add(group.getPreference(i))
            }
            list.sortBy { it.order }
            group.removeAll()
            list.forEach { group.addPreference(it) }
        }
    }

    private fun showLoggedIn(key: String, sourceId: String) {
        findPreference<PreferenceGroup>(key)?.let { group ->
            val loggedIn = viewModel.lookup[sourceId]?.let {
                (it.auth.authorizedFor and it.supportsAccess) == it.supportsAccess
            } != false
            group.summary = resources.getString(
                if (loggedIn) R.string.logged_in else R.string.logged_out
            )
        }
    }

    companion object {
        private const val GOOGLE_BOOKS_LOGIN = "google_books_login"
        private const val GOOGLE_BOOKS_LOGOUT = "google_books_logout"
        private const val GOOGLE_BOOKS_REVOKE = "google_books_revoke"
        private const val GOOGLE_BOOKS_GROUP = "google_books_source"
        private const val OPEN_LIBRARY_LOGIN = "open_library_login"
        private const val OPEN_LIBRARY_LOGOUT = "open_library_logout"
        private const val OPEN_LIBRARY_REVOKE = "open_library_revoke"
        private const val OPEN_LIBRARY_GROUP = "open_library_source"
        private const val BOOK_SOURCE_ORDER = "book_source_order"
        private const val ACCOUNTS = "accounts"
        private const val ORDER_START = 1000
    }
}

class NumberPickerPreference(context: Context, attrs: AttributeSet?) :
    DialogPreference(context, attrs) {
    
    var initialValue: Int = 0
    var minValue: Int = 0
    var maxValue: Int = 0
    var summaryString: String = $$"%1$d"

    override fun getSummary(): CharSequence {
        return Formatter().format(summaryString, initialValue, minValue, maxValue).toString()
    }

    fun doPersistInt(value: Int) {
        initialValue = value
        super.persistInt(value)
        notifyChanged()
    }
}

class NumberPickerPreferenceDialog : PreferenceDialogFragmentCompat() {
    private lateinit var numberPicker: NumberPicker

    override fun onCreateDialogView(context: Context): View {
        return NumberPicker(context).also { numberPicker = it }
    }

    override fun onBindDialogView(view: View) {
        super.onBindDialogView(view)
        numberPicker.minValue = requireArguments().getInt(NUM_MIN_VALUE)
        numberPicker.maxValue = requireArguments().getInt(NUM_MAX_VALUE)
        numberPicker.value = requireArguments().getInt(NUM_INIT_VALUE)
    }

    override fun onDialogClosed(positiveResult: Boolean) {
        if (positiveResult) {
            numberPicker.clearFocus()
            val newValue: Int = numberPicker.value
            if (preference.callChangeListener(newValue)) {
                (preference as NumberPickerPreference).doPersistInt(newValue)
                preference.summary
            }
        }
    }

    companion object {
        private const val NUM_INIT_VALUE = "NUM_INIT_VALUE"
        private const val NUM_MIN_VALUE = "NUM_MIN_VALUE"
        private const val NUM_MAX_VALUE = "NUM_MAX_VALUE"

        fun newInstance(key: String, initialValue: Int, minValue: Int, maxValue: Int): NumberPickerPreferenceDialog {
            val fragment = NumberPickerPreferenceDialog()
            val bundle = Bundle(1)
            bundle.putString(ARG_KEY, key)
            bundle.putInt(NUM_INIT_VALUE, initialValue)
            bundle.putInt(NUM_MIN_VALUE, minValue)
            bundle.putInt(NUM_MAX_VALUE, maxValue)
            fragment.arguments = bundle

            return fragment
        }
    }
}

class ButtonPreference(context: Context, attrs: AttributeSet?) :
    DialogPreference(context, attrs) {

    var askOk: String = ""
    var summaryString: String = ""
    var onClickOK: () -> Unit = {}

    override fun getSummary(): CharSequence = summaryString
}

class ButtonPreferenceDialog : PreferenceDialogFragmentCompat() {
    private lateinit var textView: TextView

    override fun onCreateDialogView(context: Context): View {
        return TextView(context).also { textView = it }
    }

    override fun onBindDialogView(view: View) {
        super.onBindDialogView(view)
        textView.gravity = Gravity.CENTER
        textView.text = requireArguments().getString(ASK_IF_OK)
    }

    override fun onDialogClosed(positiveResult: Boolean) {
        if (positiveResult) {
            textView.clearFocus()
            (preference as ButtonPreference).onClickOK()
        }
    }

    companion object {
        private const val ASK_IF_OK = "ASK_IF_OK"

        fun newInstance(key: String, askOk: String): ButtonPreferenceDialog {
            val fragment = ButtonPreferenceDialog()
            val bundle = Bundle(1)
            bundle.putString(ARG_KEY, key)
            bundle.putString(ASK_IF_OK, askOk)
            fragment.arguments = bundle

            return fragment
        }
    }
}

class OrderableListPreferenceDialogFragment : PreferenceDialogFragmentCompat() {
    private lateinit var workingList: MutableList<String>
    private lateinit var adapter: OrderableAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pref = preference as BookSourceListPreference
        workingList = pref.items.toMutableList()

    }

    override fun onBindDialogView(view: View) {
        super.onBindDialogView(view)
        val recyclerView = view.findViewById<RecyclerView>(R.id.order_recycler_view)
        recyclerView.layoutManager = LinearLayoutManager(requireContext())

        adapter = OrderableAdapter(workingList)
        recyclerView.adapter = adapter

        val touchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0
        ) {
            override fun onMove(
                rv: RecyclerView,
                source: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val fromPos = source.bindingAdapterPosition
                val toPos = target.bindingAdapterPosition
                Collections.swap(workingList, fromPos, toPos)
                adapter.notifyItemMoved(fromPos, toPos)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
        })
        touchHelper.attachToRecyclerView(recyclerView)
    }

    override fun onDialogClosed(positiveResult: Boolean) {
        if (positiveResult) {
            val pref = preference as BookSourceListPreference
            if (pref.callChangeListener(workingList)) {
                @Suppress("DEPRECATION")
                (targetFragment as SettingsFragment).orderSources( with(pref) { workingList.namesToIds() })
                pref.items = workingList
            }
        }
    }

    companion object {
        fun newInstance(key: String): OrderableListPreferenceDialogFragment {
            return OrderableListPreferenceDialogFragment().apply {
                arguments = Bundle(1).apply { putString(ARG_KEY, key) }
            }
        }
    }

    private class OrderableAdapter(private val items: List<String>) :
        RecyclerView.Adapter<OrderableAdapter.ViewHolder>() {

        class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val textView: TextView = view.findViewById(android.R.id.text1)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(android.R.layout.simple_list_item_1, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            holder.textView.text = items[position]
        }

        override fun getItemCount() = items.size
    }
}

class BookSourceListPreference @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.preference.R.attr.dialogPreferenceStyle,
    defStyleRes: Int = 0
) : DialogPreference(context, attrs, defStyleAttr, defStyleRes) {

    private val idAndName: List<Pair<String, String>> = idAndRes.map {
        Pair(it.first, context.getString(it.second))
    }
    var items: List<String> = deserialize(null)
        set(value) {
            field = value
            persistString(serialize(value))
            notifyChanged()
        }

    override fun onGetDefaultValue(a: TypedArray, index: Int): Any? {
        return a.getString(index)
    }

    override fun onSetInitialValue(defaultValue: Any?) {
        items = deserialize(null)   // Show what is currently active
    }

    private fun serialize(list: List<String>): String {
        return Json.encodeToString(list.namesToIds())
    }

    private fun deserialize(raw: String?): List<String> {
        val list = if (raw.isNullOrEmpty())
            null
        else
            Json.decodeFromString<List<String>>(raw)
        return list.idsToNames()
    }

    fun List<String>?.idsToNames(): List<String> {
        val list = if (isNullOrEmpty())
            BookSourceManager.sources.map { it.sourceId }
        else
            this
        return list.map {
            idAndName.first { id -> id.first == it }.second
        }
    }

    fun List<String>?.namesToIds(): List<String> {
        if (isNullOrEmpty())
            return emptyList()
        return map {
            idAndName.first { name -> name.second == it }.first
        }
    }

    companion object {
        private val idAndRes = listOf(
            GoogleBookLookup.kSourceId to R.string.google_books,
            OpenLibraryBookLookup.kSourceId to R.string.open_library
        )
    }
}
