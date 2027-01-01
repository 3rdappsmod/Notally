package com.omgodse.notally.viewmodels

import android.app.AlarmManager
import android.app.Application
import com.omgodse.notally.EditorState
import com.omgodse.notally.miscellaneous.Change
import com.omgodse.notally.miscellaneous.ChangeHistory
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.CharacterStyle
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.URLSpan
import android.widget.Toast
import androidx.core.text.getSpans
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.omgodse.notally.AttachmentDeleteService
import com.omgodse.notally.MarkerSpan
import com.omgodse.notally.Progress
import com.omgodse.notally.R
import com.omgodse.notally.ReminderReceiver
import com.omgodse.notally.image.Event
import com.omgodse.notally.image.ImageError
import com.omgodse.notally.miscellaneous.IO
import com.omgodse.notally.miscellaneous.Operations
import com.omgodse.notally.miscellaneous.applySpans
import com.omgodse.notally.preferences.BetterLiveData
import com.omgodse.notally.preferences.Preferences
import com.omgodse.notally.room.Audio
import com.omgodse.notally.room.BaseNote
import com.omgodse.notally.room.Color
import com.omgodse.notally.room.Folder
import com.omgodse.notally.room.Image
import com.omgodse.notally.room.ListItem
import com.omgodse.notally.room.NotallyDatabase
import com.omgodse.notally.room.Reminder
import com.omgodse.notally.room.SpanRepresentation
import com.omgodse.notally.room.Type
import com.omgodse.notally.widget.WidgetProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.util.UUID

class NotallyModel(private val app: Application) : AndroidViewModel(app) {

    private val database = NotallyDatabase.getDatabase(app)
    private val baseNoteDao = database.getBaseNoteDao()

    val textSize = Preferences.getInstance(app).textSize.value

    var isNewNote = true
    var isFirstInstance = true

    var type = Type.NOTE

    private val persistenceMutex = Mutex()
    private var deleted = false

    // The row as this editor last read or wrote it. A different row in the database
    // means that a widget or another editor has changed the note since.
    private var storedNote: BaseNote? = null

    var id = 0L
    var folder = Folder.NOTES
    val color = BetterLiveData(Color.DEFAULT)

    var title = String()
    val pinned = BetterLiveData(false)
    var timestamp = System.currentTimeMillis()
    var modifiedTimestamp = timestamp

    val labels = BetterLiveData(ArrayList<String>())

    var body: Editable = SpannableStringBuilder()

    val items = ArrayList<ListItem>()
    val images = BetterLiveData<List<Image>>(emptyList())
    val audios = BetterLiveData<List<Audio>>(emptyList())

    val addingImages = MutableLiveData<Progress>()
    val eventBus = MutableLiveData<Event<List<ImageError>>>()

    var imageRoot = IO.getExternalImagesDirectory(app)
    var audioRoot = IO.getExternalAudioDirectory(app)

    val reminder = MutableLiveData<Reminder?>(null)
    private val manager = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    val searchBus = MutableLiveData<Event<Int>>()
    val searchEnabled = BetterLiveData(false)
    var query = String()
    private var lastQuery = String()
    val marker = MarkerSpan(0) // Temporary color, NotallyActivity will assign actual color

    val historyVersion = MutableLiveData(0)
    val restoredEditor = MutableLiveData<EditorState>()
    val history = ChangeHistory { historyVersion.value = (historyVersion.value ?: 0) + 1 }

    fun editorState(start: Int = 0, end: Int = start, field: Int = -2) = EditorState(
        title, body.toString(), getFilteredSpans(body), items.map { it.copy() }, start, end, field,
    )

    fun recordEditorChange(before: EditorState, after: EditorState) {
        if (before.sameContent(after)) return
        history.addChange(object : Change {
            override val weight = before.body.length + after.body.length + before.title.length + after.title.length +
                before.items.sumOf { it.body.length } + after.items.sumOf { it.body.length }
            override fun undo() = restoreEditor(before)
            override fun redo() = restoreEditor(after)
        })
    }

    var restoringEditor = false
        private set

    private fun restoreEditor(state: EditorState) {
        restoringEditor = true
        try {
        title = state.title
        android.view.inputmethod.BaseInputConnection.removeComposingSpans(body)
        body.replace(0, body.length, state.body)
        body.getSpans<android.text.style.CharacterStyle>().forEach { body.removeSpan(it) }
        val restored = state.body.applySpans(state.spans)
        restored.getSpans<Any>().forEach { span ->
            body.setSpan(span, restored.getSpanStart(span), restored.getSpanEnd(span), restored.getSpanFlags(span))
        }
        items.clear()
        items.addAll(state.items.map { it.copy() })
        restoredEditor.value = state
        } finally { restoringEditor = false }
    }

    fun addAudio() {
        viewModelScope.launch {
            val audio = withContext(Dispatchers.IO) {
                /*
                Regenerate because the directory may have been deleted between the time of activity creation
                and audio recording
                */
                audioRoot = IO.getExternalAudioDirectory(app)
                requireNotNull(audioRoot) { "audioRoot is null" }

                /*
                If we have reached this point, an SD card (emulated or real) exists and audioRoot
                is not null. audioRoot.exists() can be false if the folder `Audio` has been deleted after
                the previous line, but audioRoot itself can't be null
                */
                val original = IO.getTempAudioFile(app)
                val name = "${UUID.randomUUID()}.m4a"
                val final = File(audioRoot, name)
                val input = FileInputStream(original)
                IO.copyStreamToFile(input, final)

                original.delete()

                val retriever = MediaMetadataRetriever()
                retriever.setDataSource(final.path)
                val duration = requireNotNull(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION))
                Audio(name, duration.toLong(), System.currentTimeMillis())
            }
            val copy = ArrayList(audios.value)
            copy.add(audio)
            audios.value = copy
            updateAudios()
        }
    }

    fun deleteAudio(audio: Audio) {
        viewModelScope.launch {
            val copy = ArrayList(audios.value)
            copy.remove(audio)
            audios.value = copy
            updateAudios()
            AttachmentDeleteService.start(app, arrayListOf(audio))
        }
    }


    fun addImages(uris: Array<Uri>) {
        val unknownName = app.getString(R.string.unknown_name)
        val unknownError = app.getString(R.string.unknown_error)
        val invalidImage = app.getString(R.string.invalid_image)
        val formatNotSupported = app.getString(R.string.image_format_not_supported)
        val errorWhileRenaming = app.getString(R.string.error_while_renaming_image)

        viewModelScope.launch {
            addingImages.value = Progress(true, 0, uris.size, false)

            val successes = ArrayList<Image>()
            val errors = ArrayList<ImageError>()

            uris.forEachIndexed { index, uri ->
                withContext(Dispatchers.IO) {
                    val document = requireNotNull(DocumentFile.fromSingleUri(app, uri))
                    val displayName = document.name ?: unknownName
                    try {
                        /*
                        Regenerate because the directory may have been deleted between the time of activity creation
                        and image addition
                         */
                        imageRoot = IO.getExternalImagesDirectory(app)
                        requireNotNull(imageRoot) { "externalRoot is null" }

                        /*
                        If we have reached this point, an SD card (emulated or real) exists and externalRoot
                        is not null. externalRoot.exists() can be false if the folder `Images` has been deleted after
                        the previous line, but externalRoot itself can't be null
                        */
                        val temp = File(imageRoot, "Temp")

                        val inputStream = requireNotNull(app.contentResolver.openInputStream(uri))
                        IO.copyStreamToFile(inputStream, temp)

                        val options = BitmapFactory.Options()
                        options.inJustDecodeBounds = true
                        BitmapFactory.decodeFile(temp.path, options)
                        val mimeType = options.outMimeType

                        if (mimeType != null) {
                            val extension = getExtensionForMimeType(mimeType)
                            if (extension != null) {
                                val name = "${UUID.randomUUID()}.$extension"
                                if (IO.renameFile(temp, name)) {
                                    successes.add(Image(name, mimeType))
                                } else {
                                    // I don't expect this error to ever happen but just in case
                                    errors.add(ImageError(displayName, errorWhileRenaming))
                                }
                            } else errors.add(ImageError(displayName, formatNotSupported))
                        } else errors.add(ImageError(displayName, invalidImage))
                    } catch (exception: Exception) {
                        errors.add(ImageError(displayName, unknownError))
                        Operations.log(app, exception)
                    }
                }

                addingImages.value = Progress(true, index + 1, uris.size, false)
            }

            addingImages.value = Progress(false, 0, 0, false)

            if (successes.isNotEmpty()) {
                val copy = ArrayList(images.value)
                copy.addAll(successes)
                images.value = copy
                updateImages()
            }

            if (errors.isNotEmpty()) {
                eventBus.value = Event(errors)
            }
        }
    }

    fun deleteImages(list: ArrayList<Image>) {
        viewModelScope.launch {
            val copy = ArrayList(images.value)
            copy.removeAll(list)
            images.value = copy
            updateImages()
            AttachmentDeleteService.start(app, list)
        }
    }

    private fun getExtensionForMimeType(type: String): String? {
        return when (type) {
            "image/png" -> "png"
            "image/jpeg" -> "jpg"
            "image/webp" -> "webp"
            else -> null
        }
    }


    fun closeSearch() {
        searchEnabled.value = false
        lastQuery = String()
        body.removeSpan(marker)
    }

    fun findNext() {
        if (query.isNotEmpty()) {
            if (query != lastQuery) {
                body.removeSpan(marker)
            }
            val lastIndex = body.getSpanEnd(marker)
            var index = body.indexOf(query, lastIndex + 1, ignoreCase = true)
            if (index == -1) {
                index = body.indexOf(query, ignoreCase = true)
            }
            if (index != -1) {
                val start = index
                val end = index + query.length
                body.setSpan(marker, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                searchBus.value = Event(end)
            } else {
                Toast.makeText(app, "No results found", Toast.LENGTH_SHORT).show()
            }
            lastQuery = query
        }
    }

    fun findPrevious() {
        if (query.isNotEmpty()) {
            if (query != lastQuery) {
                body.removeSpan(marker)
            }
            val startIndex = body.getSpanStart(marker)
            var index = body.lastIndexOf(query, startIndex - 1, ignoreCase = true)
            if (index == -1) {
                index = body.lastIndexOf(query, ignoreCase = true)
            }
            if (index != -1) {
                val start = index
                val end = index + query.length
                body.setSpan(marker, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                searchBus.value = Event(end)
            } else {
                Toast.makeText(app, "No results found", Toast.LENGTH_SHORT).show()
            }
            lastQuery = query
        }
    }


    fun togglePin() {
        pinned.value = !pinned.value
    }

    fun deleteReminder() = viewModelScope.launch {
        persistenceMutex.withLock {
            if (deleted) return@withLock
            if (reminder.value != null) {
                val modified = System.currentTimeMillis()
                baseNoteDao.updateReminder(id, null, modified)
                storedNote = storedNote?.copy(reminder = null, modifiedTimestamp = modified)
                ReminderReceiver.deleteReminders(app, manager, listOf(id))
                reminder.value = null
            }
        }
    }

    fun setReminder(reminder: Reminder) = viewModelScope.launch {
        persistenceMutex.withLock {
            if (deleted) return@withLock
            ensureBaseNoteExists()
            val modified = System.currentTimeMillis()
            baseNoteDao.updateReminder(id, reminder, modified)
            storedNote = storedNote?.copy(reminder = reminder, modifiedTimestamp = modified)
            this@NotallyModel.reminder.value = reminder
            // Schedule only after the row and its real ID have been persisted.
            ReminderReceiver.setReminder(app, manager, id, reminder.timestamp)
        }
    }


    suspend fun setState(id: Long) {
        if (id != 0L) {
            isNewNote = false

            // Room observers update list screens asynchronously after widget/other writes.
            // Load the authoritative row before opening an editor that can write it back.
            val baseNote = withContext(Dispatchers.IO) { baseNoteDao.get(id) }

            if (baseNote != null) {
                this.id = id
                load(baseNote)
            } else {
                isNewNote = true
                Toast.makeText(app, R.string.cant_find_note, Toast.LENGTH_LONG).show()
            }
        }
        // Reserve a stable ID before enabling the editor. Instance-state saving must
        // never capture 0 and then create the row asynchronously under a different ID.
        persistenceMutex.withLock { ensureBaseNoteExists() }
    }

    private fun load(baseNote: BaseNote) {
        storedNote = baseNote
        folder = baseNote.folder
        color.value = baseNote.color

        title = baseNote.title
        pinned.value = baseNote.pinned
        timestamp = baseNote.timestamp
        modifiedTimestamp = baseNote.modifiedTimestamp

        labels.value = ArrayList(baseNote.labels)

        body = baseNote.body.applySpans(baseNote.spans)

        items.clear()
        items.addAll(baseNote.items.map { it.copy() })

        images.value = baseNote.images
        audios.value = baseNote.audios
        reminder.value = baseNote.reminder
    }

    enum class StoredChange { NONE, RELOADED, DELETED }

    /**
     * Editors save when they leave the screen, so a row that differs from [storedNote] when
     * one returns was written by a widget or another editor. Load it, or the next save would
     * silently put the old contents back.
     */
    suspend fun reloadIfChangedElsewhere(): StoredChange = persistenceMutex.withLock {
        val known = storedNote
        if (deleted || known == null) return@withLock StoredChange.NONE
        val stored = withContext(Dispatchers.IO) { baseNoteDao.get(id) }
        when (stored) {
            known -> StoredChange.NONE
            null -> {
                deleted = true
                StoredChange.DELETED
            }
            else -> {
                load(stored)
                // Undoing across someone else's change would revert that change too.
                history.clear()
                StoredChange.RELOADED
            }
        }
    }

    // Call only while holding persistenceMutex; Room dispatches suspend writes off main.
    private suspend fun ensureBaseNoteExists() {
        if (id == 0L) {
            val note = getBaseNote()
            id = baseNoteDao.insert(note)
            storedNote = note.copy(id = id)
        }
    }


    suspend fun deleteBaseNote() {
        persistenceMutex.withLock {
            baseNoteDao.delete(id)
            deleted = true
        }
        WidgetProvider.sendBroadcast(app, id)
        val attachments = ArrayList(images.value + audios.value)
        if (attachments.isNotEmpty()) {
            AttachmentDeleteService.start(app, attachments)
        }
        val copy = reminder.value
        if (copy != null) {
            ReminderReceiver.deleteReminders(app, manager, listOf(id))
        }
    }

    suspend fun saveNote(discardEmptyDraft: Boolean = false): Long = persistenceMutex.withLock {
        if (deleted || id == 0L) return@withLock 0L
        // Existing notes must persist clearing their contents. A new, empty draft is
        // discarded only on explicit editor exit, not on rotation/background saving.
        if (discardEmptyDraft && isNewNote && isEmpty()) {
            baseNoteDao.delete(id)
            deleted = true
            return@withLock 0L
        }
        // Rotation cancels this save. Once started, finish it so storedNote matches the row.
        withContext(NonCancellable) {
            val note = getBaseNote()
            val previous = withContext(Dispatchers.IO) { baseNoteDao.get(id) }
            modifiedTimestamp = if (previous != null && note.copy(modifiedTimestamp = previous.modifiedTimestamp) == previous) {
                previous.modifiedTimestamp
            } else maxOf(System.currentTimeMillis(), (previous?.modifiedTimestamp ?: modifiedTimestamp) + 1)
            val saved = getBaseNote()
            baseNoteDao.insert(saved).also { storedNote = saved }
        }
    }

    private fun isEmpty(): Boolean {
        val bodyText = body.trimEnd().toString()
        return title.isBlank() &&
            bodyText.isEmpty() &&
            items.none { item -> item.body.isNotBlank() } &&
            images.value.isEmpty() &&
            audios.value.isEmpty() &&
            reminder.value == null &&
            labels.value.isEmpty() &&
            !pinned.value &&
            color.value == Color.DEFAULT
    }

    private suspend fun updateImages() = persistenceMutex.withLock {
        if (deleted) return@withLock
        ensureBaseNoteExists()
        val saved = images.value
        val modified = System.currentTimeMillis()
        baseNoteDao.updateImages(id, saved, modified)
        storedNote = storedNote?.copy(images = saved.map { it.copy() }, modifiedTimestamp = modified)
    }

    private suspend fun updateAudios() = persistenceMutex.withLock {
        if (deleted) return@withLock
        ensureBaseNoteExists()
        val saved = audios.value
        val modified = System.currentTimeMillis()
        baseNoteDao.updateAudios(id, saved, modified)
        storedNote = storedNote?.copy(audios = saved.map { it.copy() }, modifiedTimestamp = modified)
    }


    private fun getBaseNote(): BaseNote {
        val spans = getFilteredSpans(body)
        val body = this.body.trimEnd().toString()
        val items = this.items.map { it.copy(body = it.body.trim()) }.filter { it.body.isNotEmpty() }
        return BaseNote(id, type, folder, color.value, title.trim(), pinned.value, timestamp, labels.value.toList(), body, spans, items,
            images.value.map { it.copy() }, audios.value.map { it.copy() }, reminder.value, modifiedTimestamp)
    }

    private fun getFilteredSpans(spanned: Spanned): ArrayList<SpanRepresentation> {
        val representations = LinkedHashSet<SpanRepresentation>()
        spanned.getSpans<CharacterStyle>().forEach { span ->
            if (span !is MarkerSpan) {
                val end = spanned.getSpanEnd(span)
                val start = spanned.getSpanStart(span)
                val representation = SpanRepresentation(false, false, false, false, false, start, end)

                when (span) {
                    is StyleSpan -> {
                        representation.bold = span.style == Typeface.BOLD
                        representation.italic = span.style == Typeface.ITALIC
                    }

                    is URLSpan -> representation.link = true
                    is TypefaceSpan -> representation.monospace = span.family == "monospace"
                    is StrikethroughSpan -> representation.strikethrough = true
                }

                if (representation.isNotUseless()) {
                    representations.add(representation)
                }
            }
        }
        return getFilteredRepresentations(ArrayList(representations))
    }

    private fun getFilteredRepresentations(representations: ArrayList<SpanRepresentation>): ArrayList<SpanRepresentation> {
        representations.forEachIndexed { index, representation ->
            val match = representations.find { spanRepresentation ->
                spanRepresentation.isEqualInSize(representation)
            }
            if (match != null && representations.indexOf(match) != index) {
                if (match.bold) {
                    representation.bold = true
                }
                if (match.link) {
                    representation.link = true
                }
                if (match.italic) {
                    representation.italic = true
                }
                if (match.monospace) {
                    representation.monospace = true
                }
                if (match.strikethrough) {
                    representation.strikethrough = true
                }
                val copy = ArrayList(representations)
                copy[index] = representation
                copy.remove(match)
                return getFilteredRepresentations(copy)
            }
        }
        return representations
    }
}