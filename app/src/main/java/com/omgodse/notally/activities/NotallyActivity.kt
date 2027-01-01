package com.omgodse.notally.activities

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.TextWatcher
import com.omgodse.notally.EditorState
import android.widget.EditText
import androidx.core.view.doOnNextLayout
import com.omgodse.notally.view.CursorVisibility
import android.provider.Settings
import android.text.Editable
import android.util.TypedValue
import android.view.KeyEvent
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup.LayoutParams
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Observer
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import androidx.transition.Transition
import androidx.transition.TransitionManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.transition.MaterialFade
import com.omgodse.notally.R
import com.omgodse.notally.databinding.ActivityNotallyBinding
import com.omgodse.notally.databinding.DialogProgressBinding
import com.omgodse.notally.databinding.DialogReminderBinding
import com.omgodse.notally.image.ImageError
import com.omgodse.notally.miscellaneous.Constants
import com.omgodse.notally.miscellaneous.Operations
import com.omgodse.notally.miscellaneous.add
import com.omgodse.notally.preferences.TextSize
import com.omgodse.notally.recyclerview.adapter.AudioAdapter
import com.omgodse.notally.recyclerview.adapter.ErrorAdapter
import com.omgodse.notally.recyclerview.adapter.PreviewImageAdapter
import com.omgodse.notally.room.Audio
import com.omgodse.notally.room.Folder
import com.omgodse.notally.room.Frequency
import com.omgodse.notally.room.Image
import com.omgodse.notally.room.Reminder
import com.omgodse.notally.room.Type
import com.omgodse.notally.viewmodels.NotallyModel
import com.omgodse.notally.widget.WidgetProvider
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Calendar

abstract class NotallyActivity(private val type: Type) : AppCompatActivity() {

    internal lateinit var binding: ActivityNotallyBinding
    internal val model: NotallyModel by viewModels()

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            model.closeSearch()
        }
    }

    private val addImagesLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        afterInitialization {
            if (result.resultCode == Activity.RESULT_OK) {
                val uri = result.data?.data
                val clipData = result.data?.clipData
                if (uri != null) {
                    val uris = arrayOf(uri)
                    model.addImages(uris)
                } else if (clipData != null) {
                    val uris = Array(clipData.itemCount) { index -> clipData.getItemAt(index).uri }
                    model.addImages(uris)
                }
            }
        }
    }

    private val viewImagesLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        afterInitialization {
            if (result.resultCode == Activity.RESULT_OK) {
                val list = result.data?.let { IntentCompat.getParcelableArrayListExtra(it, ViewImage.DELETED_IMAGES, Image::class.java) }
                if (!list.isNullOrEmpty()) {
                    model.deleteImages(list)
                }
            }
        }
    }

    private val selectLabelsLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        afterInitialization {
            if (result.resultCode == Activity.RESULT_OK) {
                val list = result.data?.getStringArrayListExtra(SelectLabels.SELECTED_LABELS)
                if (list != null && list != model.labels.value) {
                    model.labels.value = list
                }
            }
        }
    }

    private val recordAudioLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        afterInitialization {
            if (result.resultCode == Activity.RESULT_OK) {
                model.addAudio()
            }
        }
    }

    private val playAudioLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        afterInitialization {
            if (result.resultCode == Activity.RESULT_OK) {
                val audio = result.data?.let { IntentCompat.getParcelableExtra(it, PlayAudio.AUDIO, Audio::class.java) }
                if (audio != null) {
                    model.deleteAudio(audio)
                }
            }
        }
    }

    private val alarmPermissionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        afterInitialization {
            // Bug in Samsung: Even if permission was granted result code is RESULT_CANCELED
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val manager = getSystemService(Context.ALARM_SERVICE) as AlarmManager
                if (manager.canScheduleExactAlarms()) {
                    displayReminderDialog()
                }
            }
        }
    }

    private var initialization: Job? = null
    private var finishingNote = false
    private var pendingEditorState: Bundle? = null

    // Activity results may arrive while a recreated editor is still loading from Room.
    private fun afterInitialization(action: suspend () -> Unit) {
        lifecycleScope.launch {
            initialization?.join()
            action()
        }
    }

    override fun onStart() {
        super.onStart()
        afterInitialization {
            if (finishingNote) return@afterInitialization
            when (model.reloadIfChangedElsewhere()) {
                NotallyModel.StoredChange.NONE -> {}
                // Every view, including the folder dependent menu, is set up again from the model.
                NotallyModel.StoredChange.RELOADED -> recreate()
                NotallyModel.StoredChange.DELETED -> finish()
            }
        }
    }

    // A widget or reminder opened a note while this editor was already at the top.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        afterInitialization {
            val id = intent.getLongExtra(Constants.SelectedBaseNote, 0L)
            if (id == 0L || id != model.id || finishingNote) {
                startActivity(Intent(intent).setClass(this, javaClass).setFlags(0))
            }
        }
    }

    override fun finish() {
        if (finishingNote) return
        finishingNote = true
        lifecycleScope.launch {
            initialization?.join()
            model.saveNote(discardEmptyDraft = true)
            WidgetProvider.sendBroadcast(application, model.id)
            super.finish()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("editorImeVisible",
            ViewCompat.getRootWindowInsets(binding.root)?.isVisible(WindowInsetsCompat.Type.ime()) == true)
        if (model.isFirstInstance) return
        outState.putLong("id", model.id)
        outState.putBoolean("isNewNote", model.isNewNote)
        lifecycleScope.launch {
            model.saveNote()
            WidgetProvider.sendBroadcast(application, model.id)
        }
    }


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingEditorState = savedInstanceState
        onBackPressedDispatcher.addCallback(this, backCallback)
        model.type = type
        model.marker.color = ContextCompat.getColor(this, R.color.highlight)
        enableEdgeToEdge()
        initialiseBinding()
        setContentView(binding.root)
        setupInsets()
        binding.FastScroll.bind(binding.ScrollView)

        initialization = lifecycleScope.launch {
            if (model.isFirstInstance) {
                val persistedId = savedInstanceState?.takeIf { it.containsKey("id") }?.getLong("id")
                val selectedId = intent.getLongExtra(Constants.SelectedBaseNote, 0L)
                val id = persistedId ?: selectedId
                model.setState(id)
                if (savedInstanceState?.containsKey("isNewNote") == true) {
                    model.isNewNote = savedInstanceState.getBoolean("isNewNote")
                }

                if (model.isNewNote && id == 0L && intent.action == Intent.ACTION_SEND) {
                    handleSharedNote()
                }

                model.isFirstInstance = false
            }

            setupListeners()
            setStateFromModel()

            configureUI()
            setupEditorHistory()
            binding.ScrollView.visibility = View.VISIBLE
        }
    }


    override fun onPostResume() {
        super.onPostResume()
        val state = pendingEditorState ?: return
        pendingEditorState = null
        lifecycleScope.launch {
            initialization?.join()
            binding.root.post {
                if (!isFinishing && !isDestroyed) restoreEditorState(state)
            }
        }
    }

    protected open fun restoreEditorState(state: Bundle) {
        if (state.getBoolean("editorImeVisible")) {
            showIme(binding.root)
        }
    }

    protected fun showIme(view: View) {
        WindowCompat.getInsetsController(window, view).show(WindowInsetsCompat.Type.ime())
    }

    protected fun captureEditorState(): EditorState {
        val editor = binding.root.findFocus() as? EditText
        val field = when (editor) {
            binding.EnterTitle -> -2
            binding.EnterBody -> -1
            else -> editor?.let { binding.RecyclerView.findContainingViewHolder(it)?.bindingAdapterPosition } ?: -2
        }
        return model.editorState(editor?.selectionStart ?: 0, editor?.selectionEnd ?: 0, field)
    }

    private val historyWatchers = ArrayList<Pair<EditText, TextWatcher>>()
    private var editorHistoryReady = false

    protected fun recordEdit(action: () -> Unit) {
        if (!editorHistoryReady || model.restoringEditor) { action(); return }
        val before = captureEditorState()
        action()
        model.recordEditorChange(before, captureEditorState())
    }

    protected open fun restoreHistorySelection(state: EditorState) {
        val editor = if (state.field == -1) binding.EnterBody else binding.EnterTitle
        editor.requestFocus()
        editor.setSelection(state.selectionStart.coerceIn(0, editor.length()), state.selectionEnd.coerceIn(0, editor.length()))
        editor.post { CursorVisibility.reveal(editor) }
    }

    private fun setupEditorHistory() {
        editorHistoryReady = true
        fun watch(editor: EditText) {
            val watcher = object : TextWatcher {
                private var before: EditorState? = null
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                    before = if (model.restoringEditor) null else captureEditorState()
                }
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    before?.let { model.recordEditorChange(it, captureEditorState()) }
                    before = null
                }
            }
            editor.addTextChangedListener(watcher)
            historyWatchers.add(editor to watcher)
        }
        watch(binding.EnterTitle)
        watch(binding.EnterBody)
        model.historyVersion.observe(this) {
            binding.Undo.isEnabled = model.history.canUndo()
            binding.Redo.isEnabled = model.history.canRedo()
            binding.Undo.alpha = if (binding.Undo.isEnabled) 1f else 0.35f
            binding.Redo.alpha = if (binding.Redo.isEnabled) 1f else 0.35f
        }
        model.restoredEditor.observe(this) { state ->
            if (model.restoringEditor) {
                binding.EnterTitle.setText(model.title)
                binding.RecyclerView.adapter?.notifyDataSetChanged()
                binding.root.post { if (!isDestroyed && !isFinishing) restoreHistorySelection(state) }
            }
        }
        binding.Undo.setOnClickListener { applyHistory(false) }
        binding.Redo.setOnClickListener { applyHistory(true) }
        binding.JumpTop.setOnClickListener { binding.ScrollView.scrollTo(0, 0) }
        binding.JumpBottom.setOnClickListener { binding.ScrollView.scrollTo(0, binding.ScrollView.getChildAt(0).height) }
    }

    private fun applyHistory(redo: Boolean) {
        (binding.root.findFocus() as? EditText)?.text?.let(android.view.inputmethod.BaseInputConnection::removeComposingSpans)
        if (redo) model.history.redo() else model.history.undo()
        binding.root.post {
            val editor = binding.root.findFocus() as? EditText
            if (!isDestroyed && editor != null) {
                (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).restartInput(editor)
            }
        }
    }

    override fun onDestroy() {
        historyWatchers.forEach { (editor, watcher) -> editor.removeTextChangedListener(watcher) }
        historyWatchers.clear()
        super.onDestroy()
    }

    private fun setupInsets() {
        val root = binding.root
        val initialLeft = root.paddingLeft
        val initialTop = root.paddingTop
        val initialRight = root.paddingRight
        val initialBottom = root.paddingBottom

        var previousImeBottom = 0
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(
                initialLeft + bars.left,
                initialTop + bars.top,
                initialRight + bars.right,
                initialBottom + maxOf(bars.bottom, insets.getInsets(WindowInsetsCompat.Type.ime()).bottom),
            )
            if (imeBottom > previousImeBottom) {
                binding.ScrollView.doOnNextLayout {
                    binding.ScrollView.post { (binding.ScrollView.findFocus() as? EditText)?.let(CursorVisibility::reveal) }
                }
            }
            previousImeBottom = imeBottom
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQUEST_NOTIFICATION_PERMISSION -> {
                if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                    checkAlarmPermission()
                }
            }
            REQUEST_AUDIO_PERMISSION -> {
                if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                    recordAudio()
                } else handleRejection()
            }
        }
    }


    abstract fun configureUI()

    open fun setupListeners() {
        binding.EnterTitle.doAfterTextChanged { text ->
            // Keep exactly what is being edited for Undo/Redo; normalize only when saving.
            model.title = requireNotNull(text).toString()
        }
    }

    open fun setStateFromModel() {
        val formatter = DateFormat.getDateInstance(DateFormat.FULL)
        binding.DateCreated.text = formatter.format(model.timestamp)

        binding.EnterTitle.setText(model.title)

        binding.EnterBody.setEditableFactory(object : Editable.Factory() {

            override fun newEditable(source: CharSequence?): Editable {
                return model.body
            }
        })
        val end = model.body.getSpanEnd(model.marker)
        if (end != -1) {
            binding.EnterBody.requestFocus()
            binding.EnterBody.setSelection(end)
        }
    }


    private fun handleSharedNote() {
        val title = intent.getStringExtra(Intent.EXTRA_SUBJECT)

        val string = intent.getStringExtra(Intent.EXTRA_TEXT)
        val charSequence = intent.getCharSequenceExtra(Operations.extraCharSequence)
        val body = charSequence ?: string

        if (body != null) {
            model.body = Editable.Factory.getInstance().newEditable(body)
        }
        if (title != null) {
            model.title = title
        }
    }


    private fun checkAudioPermission() {
        val permission = Manifest.permission.RECORD_AUDIO
        if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            if (shouldShowRequestPermissionRationale(permission)) {
                MaterialAlertDialogBuilder(this)
                    .setMessage(R.string.please_grant_notally_audio)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.continue_) { _, _ ->
                        requestPermissions(arrayOf(permission), REQUEST_AUDIO_PERMISSION)
                    }
                    .show()
            } else requestPermissions(arrayOf(permission), REQUEST_AUDIO_PERMISSION)
        } else recordAudio()
    }

    private fun checkAlarmPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            if (manager.canScheduleExactAlarms()) {
                displayReminderDialog()
            } else {
                MaterialAlertDialogBuilder(this)
                    .setMessage(R.string.please_grant_notally_alarm)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.continue_) { _, _ ->
                        val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                        intent.data = Uri.parse("package:$packageName")
                        alarmPermissionLauncher.launch(intent)
                    }
                    .show()
            }
        } else displayReminderDialog()
    }

    private fun checkNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val permission = Manifest.permission.POST_NOTIFICATIONS
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                if (shouldShowRequestPermissionRationale(permission)) {
                    MaterialAlertDialogBuilder(this)
                        .setMessage(R.string.please_grant_notally_notification)
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton(R.string.continue_) { _, _ ->
                            requestPermissions(arrayOf(permission), REQUEST_NOTIFICATION_PERMISSION)
                        }
                        .show()
                } else requestPermissions(arrayOf(permission), REQUEST_NOTIFICATION_PERMISSION)
            } else checkAlarmPermission()
        } else checkAlarmPermission()
    }


    private fun recordAudio() {
        if (model.audioRoot != null) {
            val intent = Intent(this, RecordAudio::class.java)
            recordAudioLauncher.launch(intent)
        } else Toast.makeText(this, R.string.insert_an_sd_card_audio, Toast.LENGTH_LONG).show()
    }

    private fun handleRejection() {
        MaterialAlertDialogBuilder(this)
            .setMessage(R.string.to_record_audio)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.settings) { _, _ ->
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                intent.data = Uri.parse("package:${packageName}")
                startActivity(intent)
            }
            .show()
    }

    private fun selectImages() {
        if (model.imageRoot != null) {
            val intent = Intent(Intent.ACTION_GET_CONTENT)
            intent.type = "image/*"
            intent.putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            intent.addCategory(Intent.CATEGORY_OPENABLE)
            addImagesLauncher.launch(intent)
        } else Toast.makeText(this, R.string.insert_an_sd_card_images, Toast.LENGTH_LONG).show()
    }


    private fun share() {
        val body = when (type) {
            Type.NOTE -> model.body
            Type.LIST -> Operations.getBody(model.items)
        }
        Operations.shareNote(this, model.title, body)
    }

    private fun label() {
        val intent = Intent(this, SelectLabels::class.java)
        intent.putStringArrayListExtra(SelectLabels.SELECTED_LABELS, model.labels.value)
        selectLabelsLauncher.launch(intent)
    }

    private fun delete() {
        model.folder = Folder.DELETED
        finish()
    }

    private fun restore() {
        model.folder = Folder.NOTES
        finish()
    }

    private fun archive() {
        model.folder = Folder.ARCHIVED
        finish()
    }

    private fun deleteForever() {
        MaterialAlertDialogBuilder(this)
            .setMessage(R.string.delete_note_forever)
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch {
                    model.deleteBaseNote()
                    super.finish()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }


    private fun setupColor() {
        model.color.observe(this, Observer { color ->
            val colorInt = Operations.extractColor(color, this)
            binding.root.setBackgroundColor(colorInt)
            binding.RecyclerView.setBackgroundColor(colorInt)
            binding.Toolbar.backgroundTintList = ColorStateList.valueOf(colorInt)
            binding.Search.backgroundTintList = ColorStateList.valueOf(colorInt)
            WindowCompat.getInsetsController(window, binding.root).isAppearanceLightStatusBars = Operations.isColorLight(colorInt)
        })
    }


    private fun setupImages() {
        val adapter = PreviewImageAdapter(model.imageRoot) { position ->
            val intent = Intent(this, ViewImage::class.java)
            intent.putExtra(ViewImage.POSITION, position)
            intent.putExtra(Constants.SelectedBaseNote, model.id)
            viewImagesLauncher.launch(intent)
        }

        adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {

            override fun onItemRangeInserted(positionStart: Int, itemCount: Int) {
                binding.ImagePreview.scrollToPosition(positionStart)
            }
        })

        binding.ImagePreview.setHasFixedSize(true)
        binding.ImagePreview.adapter = adapter
        binding.ImagePreview.layoutManager = LinearLayoutManager(this, RecyclerView.HORIZONTAL, false)
        PagerSnapHelper().attachToRecyclerView(binding.ImagePreview)

        model.images.observe(this, Observer { list ->
            adapter.submitList(list)
            binding.ImagePreview.isVisible = list.isNotEmpty()
        })

        val dialogBinding = DialogProgressBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.adding_images)
            .setView(dialogBinding.root)
            .setCancelable(false)
            .create()

        model.addingImages.observe(this, Observer { progress ->
            if (progress.inProgress) {
                dialog.show()
                dialogBinding.ProgressBar.max = progress.total
                dialogBinding.ProgressBar.setProgress(progress.current, true)
                dialogBinding.Count.text = getString(R.string.count, progress.current, progress.total)
            } else dialog.dismiss()
        })

        model.eventBus.observe(this, Observer { event ->
            event.handle { errors -> displayImageErrors(errors) }
        })
    }

    private fun displayImageErrors(errors: List<ImageError>) {
        val recyclerView = RecyclerView(this)
        recyclerView.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        recyclerView.adapter = ErrorAdapter(errors)
        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.scrollIndicators = View.SCROLL_INDICATOR_TOP or View.SCROLL_INDICATOR_BOTTOM

        val title = resources.getQuantityString(R.plurals.cant_add_images, errors.size, errors.size)
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(recyclerView)
            .setNegativeButton(R.string.cancel, null)
            .setCancelable(false)
            .show()
    }

    private fun setupAudios() {
        val adapter = AudioAdapter { position: Int ->
            if (position != -1) {
                val audio = model.audios.value[position]
                val intent = Intent(this, PlayAudio::class.java)
                intent.putExtra(PlayAudio.AUDIO, audio)
                playAudioLauncher.launch(intent)
            }
        }
        binding.AudioRecyclerView.adapter = adapter

        model.audios.observe(this, Observer { list ->
            adapter.submitList(list)
            binding.AudioHeader.isVisible = list.isNotEmpty()
            binding.AudioRecyclerView.isVisible = list.isNotEmpty()
        })
    }


    private fun setupReminder() {
        val padding = (resources.displayMetrics.density * 16).toInt()
        val formatter = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        model.reminder.observe(this, Observer { reminder ->
            if (reminder != null) {
                val date = formatter.format(reminder.timestamp)
                binding.Reminder.text = when (reminder.frequency) {
                    Frequency.ONCE -> date
                    Frequency.DAILY -> getString(R.string.repeats_daily, date)
                    Frequency.MONTHLY -> getString(R.string.repeats_monthly, date)
                }
                binding.Reminder.visibility = View.VISIBLE
                binding.DateCreated.updatePadding(bottom = 0)
            } else {
                binding.Reminder.visibility = View.GONE
                binding.DateCreated.updatePadding(bottom = padding)
            }
        })

        binding.Reminder.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setItems(R.array.reminder) { _, which ->
                    when (which) {
                        0 -> displayReminderDialog()
                        1 -> model.deleteReminder()
                    }
                }
                .show()
        }
    }

    private fun displayReminderDialog() {
        val dialogBinding = DialogReminderBinding.inflate(layoutInflater)

        var selectedYear = -1
        var selectedMonth = -1
        var selectedDay = -1
        var selectedHour = -1
        var selectedMinute = -1

        val dateFormatter = DateFormat.getDateInstance(DateFormat.FULL)
        val timeFormatter = DateFormat.getTimeInstance(DateFormat.SHORT)

        val dateListener = DatePickerDialog.OnDateSetListener { _, year, month, dayOfMonth ->
            selectedYear = year
            selectedMonth = month
            selectedDay = dayOfMonth
            val calendar = Calendar.getInstance()
            calendar.clear()
            calendar.set(selectedYear, selectedMonth, selectedDay)
            dialogBinding.Date.text = dateFormatter.format(calendar.timeInMillis)
        }
        val timeListener = TimePickerDialog.OnTimeSetListener { _, hourOfDay, minute ->
            selectedHour = hourOfDay
            selectedMinute = minute
            val calendar = Calendar.getInstance()
            calendar.clear()
            calendar.set(Calendar.HOUR_OF_DAY, selectedHour)
            calendar.set(Calendar.MINUTE, selectedMinute)
            dialogBinding.Time.text = timeFormatter.format(calendar.timeInMillis)
        }
        dialogBinding.Date.setOnClickListener {
            val calendar = Calendar.getInstance()
            val year = calendar.get(Calendar.YEAR)
            val month = calendar.get(Calendar.MONTH)
            val day = calendar.get(Calendar.DAY_OF_MONTH)
            val dialog = DatePickerDialog(this, dateListener, year, month, day)
            dialog.datePicker.minDate = calendar.timeInMillis
            dialog.show()
        }
        dialogBinding.Time.setOnClickListener {
            val calendar = Calendar.getInstance()
            val hour = calendar.get(Calendar.HOUR_OF_DAY)
            val minute = calendar.get(Calendar.MINUTE)
            TimePickerDialog(this, timeListener, hour, minute, false).show()
        }

        var selectedFrequency = 0
        val labels = resources.getStringArray(R.array.frequencies)
        dialogBinding.Frequency.text = labels[selectedFrequency]
        dialogBinding.Frequency.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.select_frequency)
                .setSingleChoiceItems(labels, selectedFrequency) { dialog, which ->
                    selectedFrequency = which
                    dialogBinding.Frequency.text = labels[selectedFrequency]
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.set_reminder)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.save) { _, _ ->
                if (selectedYear != -1 && selectedHour != -1) {
                    val frequency = Frequency.entries[selectedFrequency]
                    val calendar = Calendar.getInstance()
                    calendar.clear()
                    calendar.set(selectedYear, selectedMonth, selectedDay, selectedHour, selectedMinute)
                    val reminder = Reminder(calendar.timeInMillis, frequency)
                    model.setReminder(reminder)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }


    private fun setupSearch() {
        binding.Search.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        val menu = binding.Search.menu
        menu.add(R.string.previous, R.drawable.previous) { model.findPrevious() }
        menu.add(R.string.next, R.drawable.next) { model.findNext() }

        val manager = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager

        val transition = MaterialFade()
        transition.secondaryAnimatorProvider = null
        transition.addListener(object : Transition.TransitionListener {

            override fun onTransitionEnd(transition: Transition) {
                if (binding.Search.visibility == View.VISIBLE) {
                    binding.EnterSearchKeyword.requestFocus()
                    showIme(binding.EnterSearchKeyword)
                } else {
                    binding.EnterSearchKeyword.text.clear()
                    manager.hideSoftInputFromWindow(binding.EnterSearchKeyword.windowToken, 0)
                }
            }

            override fun onTransitionStart(transition: Transition) {}

            override fun onTransitionCancel(transition: Transition) {}

            override fun onTransitionPause(transition: Transition) {}

            override fun onTransitionResume(transition: Transition) {}
        })

        model.searchEnabled.observe(this, Observer { enabled ->
            backCallback.isEnabled = enabled
            TransitionManager.beginDelayedTransition(binding.ToolbarContainer, transition)
            if (enabled) {
                binding.Search.visibility = View.VISIBLE
            } else {
                binding.Search.visibility = View.GONE
            }
        })

        model.searchBus.observe(this) { event ->
            event.handle { end ->
                binding.EnterBody.requestFocus()
                binding.EnterBody.setSelection(end)
            }
        }

        binding.EnterSearchKeyword.setText(model.query)
        binding.EnterSearchKeyword.doAfterTextChanged { text ->
            model.query = requireNotNull(text).trim().toString()
        }

        binding.EnterSearchKeyword.setOnEditorActionListener { _, actionId, event ->
            val searchPressed = (actionId == EditorInfo.IME_ACTION_SEARCH)
            val enterPressed = if (event != null) {
                event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            } else false

            if (searchPressed || enterPressed) {
                model.findNext()
            }

            return@setOnEditorActionListener false
        }
    }

    private fun setupToolbar() {
        binding.Toolbar.setNavigationOnClickListener { finish() }

        val menu = binding.Toolbar.menu

        val pin = binding.PinNote
        pin.setOnClickListener { model.togglePin() }
        model.pinned.observe(this, Observer { pinned ->
            bindPinned(pin, pinned)
        })

        binding.ShareNote.setOnClickListener { share() }
        menu.add(R.string.labels, R.drawable.label) { label() }
        if (model.type == Type.NOTE) {
            menu.add(R.string.search, R.drawable.search) { model.searchEnabled.value = true }
        }
        menu.add(R.string.add_images, R.drawable.add_images) { selectImages() }

        menu.add(R.string.record_audio, R.drawable.record_audio) { checkAudioPermission() }

        menu.add(R.string.set_reminder, R.drawable.reminder) { checkNotificationPermission() }

        when (model.folder) {
            Folder.NOTES -> {
                menu.add(R.string.delete, R.drawable.delete) { delete() }
                menu.add(R.string.archive, R.drawable.archive) { archive() }
            }
            Folder.DELETED -> {
                menu.add(R.string.restore, R.drawable.restore) { restore() }
                menu.add(R.string.delete_forever, R.drawable.delete) { deleteForever() }
            }
            Folder.ARCHIVED -> {
                menu.add(R.string.delete, R.drawable.delete) { delete() }
                menu.add(R.string.unarchive, R.drawable.unarchive) { restore() }
            }
        }
        // Keep the six editor actions in one fixed order; other commands stay in overflow.
        for (index in 0 until menu.size()) {
            menu.getItem(index).setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        }
    }

    private fun initialiseBinding() {
        binding = ActivityNotallyBinding.inflate(layoutInflater)
        when (type) {
            Type.NOTE -> {
                binding.AddItem.visibility = View.GONE
                binding.RecyclerView.visibility = View.GONE
            }
            Type.LIST -> {
                binding.EnterBody.visibility = View.GONE
            }
        }

        val bodySize = TextSize.getDisplayBodySize(model.textSize)

        binding.EnterTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, TextSize.getEditTitleSize(model.textSize))
        binding.DateCreated.setTextSize(TypedValue.COMPLEX_UNIT_SP, bodySize)
        binding.Reminder.setTextSize(TypedValue.COMPLEX_UNIT_SP, bodySize)
        binding.EnterBody.setTextSize(TypedValue.COMPLEX_UNIT_SP, TextSize.getEditBodySize(model.textSize))

        model.labels.observe(this, Observer { labels ->
            Operations.bindLabels(binding.LabelGroup, labels, bodySize)
        })

        setupColor()
        setupImages()
        setupAudios()
        setupReminder()
        setupToolbar()
        setupSearch()

        binding.root.isSaveFromParentEnabled = false
    }


    private fun bindPinned(item: android.widget.ImageButton, pinned: Boolean) {
        val icon: Int
        val title: Int
        if (pinned) {
            icon = R.drawable.unpin
            title = R.string.unpin
        } else {
            icon = R.drawable.pin
            title = R.string.pin
        }
        item.contentDescription = getString(title)
        item.tooltipText = getString(title)
        item.setImageResource(icon)
    }

    companion object {
        private const val REQUEST_NOTIFICATION_PERMISSION = 32
        private const val REQUEST_AUDIO_PERMISSION = 36
    }
}