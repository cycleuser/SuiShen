package com.cycleuser.suishen.ui

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.cycleuser.suishen.R
import com.cycleuser.suishen.agent.AgentRuntime
import com.cycleuser.suishen.databinding.FragmentModelsBinding
import android.widget.ArrayAdapter
import com.cycleuser.suishen.llm.DownloadHub
import com.cycleuser.suishen.llm.Hub
import com.cycleuser.suishen.llm.HubRepo
import com.cycleuser.suishen.llm.HubSort
import com.cycleuser.suishen.llm.HubSource
import com.cycleuser.suishen.llm.LocalModel
import com.cycleuser.suishen.llm.SenseEngine
import com.cycleuser.suishen.llm.SenseModel
import com.cycleuser.suishen.llm.ModelManager
import com.cycleuser.suishen.llm.humanSize
import com.cycleuser.suishen.util.AppLog
import com.cycleuser.suishen.util.Prefs
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Bring your own model.
 *
 * Three ways in: the bundled small model (unpacked from the APK on first run),
 * the curated catalogue, and a pasted URL or a picked file for anything else.
 */
class ModelsFragment : Fragment() {

    private var _binding: FragmentModelsBinding? = null
    private val binding get() = _binding!!

    private lateinit var prefs: Prefs
    private lateinit var localAdapter: LocalModelAdapter
    private lateinit var remoteAdapter: RemoteModelAdapter
    private lateinit var hubAdapter: HubRepoAdapter
    private lateinit var senseAdapter: SenseModelAdapter
    private var local: List<LocalModel> = emptyList()
    private var sort: HubSort = HubSort.DOWNLOADS

    /** ModelScope first: it is the faster of the two here, and needs no account. */
    private val searchSource: HubSource
        get() = if (binding.sourceHf.isChecked) HubSource.HF_MIRROR else HubSource.MODELSCOPE

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importFile(uri)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentModelsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        prefs = Prefs(requireContext())

        localAdapter = LocalModelAdapter(
            activePath = { prefs.modelPath },
            onUse = { model -> useModel(model) },
            onDelete = { model -> confirmDelete(model) },
        )
        remoteAdapter = RemoteModelAdapter(
            installed = { local.map { it.file.name }.toSet() },
            busy = { DownloadHub.running },
            onDownload = { model -> startDownload(model.urls, model.fileName, model.label) },
        )
        senseAdapter = SenseModelAdapter(
            installed = { sense -> sense.installed(requireContext()) },
            active = { sense -> senseActive(sense) },
            busy = { DownloadHub.running },
            onDownload = { sense -> downloadSense(sense) },
            onUse = { sense -> useSense(sense) },
        )

        binding.localList.layoutManager = LinearLayoutManager(requireContext())
        binding.localList.adapter = localAdapter
        binding.remoteList.layoutManager = LinearLayoutManager(requireContext())
        binding.remoteList.adapter = remoteAdapter
        binding.senseList.layoutManager = LinearLayoutManager(requireContext())
        binding.senseList.adapter = senseAdapter
        senseAdapter.submitList(ModelManager.senseCatalog())

        binding.urlButton.setOnClickListener { downloadFromUrl() }
        binding.importButton.setOnClickListener { pickFile.launch(arrayOf("*/*")) }
        binding.downloadCancel.setOnClickListener {
            DownloadHub.cancel()
            binding.downloadCard.isVisible = false
        }

        hubAdapter = HubRepoAdapter(
            meta = { repo ->
                getString(
                    R.string.models_search_result_meta,
                    compact(repo.downloads),
                    compact(repo.likes),
                    repo.updated.ifBlank { "—" },
                ) + if (repo.detail.isBlank()) "" else "  ·  ${repo.detail}"
            },
            onClick = { repo -> listFiles(repo) },
        )
        binding.searchList.layoutManager = LinearLayoutManager(requireContext())
        binding.searchList.adapter = hubAdapter

        binding.sortSpinner.adapter = ArrayAdapter.createFromResource(
            requireContext(),
            R.array.hub_sorts,
            android.R.layout.simple_spinner_dropdown_item,
        )
        binding.sortSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long,
            ) {
                sort = HubSort.entries[position]
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }

        binding.searchButton.setOnClickListener { runSearch() }
        binding.searchInput.setOnEditorActionListener { _, _, _ ->
            runSearch()
            true
        }
        binding.ggufOnly.setOnCheckedChangeListener { _, _ -> runSearch() }

        remoteAdapter.submitList(ModelManager.catalog())
        observeDownload()
        refresh()
    }

    private fun observeDownload() {
        val owner = viewLifecycleOwner
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    DownloadHub.state.collect { state ->
                        binding.downloadCard.isVisible = state != null
                        if (state != null) {
                            binding.downloadLabel.text =
                                getString(
                                    R.string.models_downloading,
                                    state.fileName,
                                    state.percent,
                                    humanSize(state.bytesDone),
                                    humanSize(state.bytesTotal),
                                ) + if (state.urlIndex > 0) {
                                    "  " + getString(R.string.models_mirror, state.urlIndex + 1)
                                } else {
                                    ""
                                }
                            binding.downloadProgress.isIndeterminate = state.bytesTotal <= 0
                            if (state.bytesTotal > 0) binding.downloadProgress.setProgressCompat(
                                state.percent,
                                true,
                            )
                            remoteAdapter.notifyDataSetChanged()
                        }
                    }
                }
                launch {
                    DownloadHub.message.collect { message ->
                        if (!message.isNullOrBlank()) {
                            toast(message)
                            refresh()
                        }
                    }
                }
            }
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        // Tabs are hidden now rather than destroyed, so nothing rebuilds the view
        // when you come back: what changed while the tab was out of sight (a
        // download finishing, a model removed elsewhere) has to be picked up here.
        if (!hidden && isAdded) refresh()
    }

    private fun refresh() {
        val context = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            local = withContext(Dispatchers.IO) { ModelManager.listLocal(context) }
            localAdapter.submitList(local)
            binding.emptyHint.isVisible = local.isEmpty()
            remoteAdapter.notifyDataSetChanged()
            senseAdapter.notifyDataSetChanged()

            // The toolbar answers "what is on this phone" in one line: how many
            // models, how much of the shelf they take, and how much room is left,
            // because a screen about multi-gigabyte downloads without a free-space
            // readout makes every tap a guess.
            val totalBytes = local.sumOf { it.sizeBytes }
            val free = runCatching {
                android.os.StatFs(ModelManager.modelsDir(context).absolutePath).availableBytes
            }.getOrDefault(0L)
            binding.modelsToolbar.subtitle =
                getString(R.string.models_status, local.size, humanSize(totalBytes), humanSize(free))

            // First launch: nothing selected and nothing installed, so unpack the
            // model that shipped in the APK rather than leaving the user stuck.
            if (local.isEmpty() && prefs.modelPath == null && ModelManager.hasBundledAsset(context)) {
                prepareBundled()
            } else if (prefs.modelPath == null && local.isNotEmpty()) {
                useModel(local.first(), quiet = true)
            }
        }
    }

    private fun prepareBundled() {
        val context = requireContext()
        val progress = binding.bundledProgress
        val hint = binding.bundledHint
        progress.isVisible = true
        hint.isVisible = true
        viewLifecycleOwner.lifecycleScope.launch {
            // Unpacking is a copy of a couple of hundred megabytes out of the APK.
            // Run on the calling thread it is a multi-second freeze behind the
            // progress bar - and this is the very first launch, the worst possible
            // moment to look dead. The bar has to be painted from the main thread,
            // so each tick is posted back rather than touched from here.
            val path = withContext(Dispatchers.IO) {
                ModelManager.provisionBundled(context) { done, total ->
                    progress.post {
                        if (!isAdded) return@post
                        progress.isIndeterminate = total <= 0
                        if (total > 0) {
                            val percent = ((done * 100) / total).toInt().coerceIn(0, 100)
                            progress.setProgressCompat(percent, true)
                            hint.text = getString(R.string.models_unpacking, percent)
                        }
                    }
                }
            }
            progress.isVisible = false
            hint.isVisible = false
            if (path != null) {
                prefs.modelPath = path
                toast(getString(R.string.models_bundled_ready))
            }
            refresh()
        }
    }

    private fun useModel(model: LocalModel, quiet: Boolean = false) {
        if (prefs.modelPath == model.path) return
        prefs.modelPath = model.path
        AgentRuntime.unload()
        AgentRuntime.refreshTools()
        if (!quiet) toast(getString(R.string.models_will_load, model.displayName))
        refresh()
    }

    private fun confirmDelete(model: LocalModel) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(model.displayName)
            .setMessage(getString(R.string.models_delete_confirm, model.displayName, model.prettySize))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.models_delete) { _, _ ->
                if (ModelManager.delete(model)) {
                    if (prefs.modelPath == model.path) {
                        prefs.modelPath = null
                        AgentRuntime.unload()
                    }
                    toast(getString(R.string.models_deleted))
                    refresh()
                } else {
                    toast(getString(R.string.models_delete_failed))
                }
            }
            .show()
    }

    private fun downloadFromUrl() {
        val input = binding.urlInput.text?.toString()?.trim().orEmpty()
        if (input.isEmpty()) {
            toast(getString(R.string.models_custom_url))
            return
        }
        val urls = ModelManager.resolveDownloadUrls(input)
        if (urls == null) {
            toast(getString(R.string.models_bad_url))
            return
        }
        startDownload(urls, ModelManager.fileNameFor(urls.first()), input.take(40))
        binding.urlInput.setText("")
    }

    private fun startDownload(urls: List<String>, fileName: String, label: String, onDone: (() -> Unit)? = null) {
        if (DownloadHub.running) {
            toast(getString(R.string.models_download_busy))
            return
        }
        AppLog.i("models", "downloading $label -> $fileName from ${urls.first()}")
        DownloadHub.start(requireContext(), urls, fileName) { file ->
            if (file != null) {
                activity?.runOnUiThread {
                    refresh()
                    onDone?.invoke()
                }
            }
        }
    }

    // -- sensory models -----------------------------------------------------

    /** True when this pair is the one the microphone and the image button use. */
    private fun senseActive(model: SenseModel): Boolean {
        val context = requireContext()
        val ears = model.slot == SenseEngine.Slot.EARS
        val modelPath = if (ears) prefs.earsModelPath else prefs.eyesModelPath
        val mmprojPath = if (ears) prefs.earsMmprojPath else prefs.eyesMmprojPath
        return modelPath == model.modelFile(context).absolutePath &&
            mmprojPath == model.mmprojFile(context).absolutePath
    }

    /**
     * Fetches a pair, one file at a time.
     *
     * The downloader runs a single transfer at a time, so the model comes first
     * and the encoder starts when the model's callback fires. For the
     * Qwen3.5-0.8B pair the weights are usually already on the phone, and then
     * only the 205 MB encoder is fetched.
     */
    private fun downloadSense(model: SenseModel) {
        val context = requireContext()
        if (DownloadHub.running) {
            toast(getString(R.string.models_download_busy))
            return
        }
        val weights = model.modelFile(context)
        val haveWeights = weights.isFile && weights.length() == model.modelBytes
        if (!haveWeights) {
            startDownload(model.modelUrls, model.modelFileName, model.label) {
                downloadSenseEncoder(model)
            }
        } else {
            downloadSenseEncoder(model)
        }
    }

    private fun downloadSenseEncoder(model: SenseModel) {
        val context = requireContext()
        val encoder = model.mmprojFile(context)
        if (encoder.isFile && encoder.length() == model.mmprojBytes) {
            refresh()
            return
        }
        startDownload(model.mmprojUrls, model.mmprojFileName, "${model.label} — encoder") {
            senseAdapter.notifyDataSetChanged()
            toast(getString(R.string.sense_ready_hint))
        }
    }

    /** Makes the pair the one the microphone uses, and drops whatever was loaded. */
    private fun useSense(model: SenseModel) {
        val context = requireContext()
        SenseEngine.unload()
        if (model.slot == SenseEngine.Slot.EARS) {
            prefs.earsModelPath = model.modelFile(context).absolutePath
            prefs.earsMmprojPath = model.mmprojFile(context).absolutePath
        } else {
            prefs.eyesModelPath = model.modelFile(context).absolutePath
            prefs.eyesMmprojPath = model.mmprojFile(context).absolutePath
        }
        AppLog.i("models", "senses: ${model.id} for ${model.slot}")
        senseAdapter.notifyDataSetChanged()
        toast(getString(R.string.sense_selected, model.label))
    }

    private fun importFile(uri: Uri) {
        val context = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            binding.downloadCard.isVisible = true
            binding.downloadLabel.text = getString(R.string.models_copying)
            binding.downloadProgress.isIndeterminate = true
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val name = queryName(uri) ?: "imported-${System.currentTimeMillis()}.gguf"
                    val target = File(ModelManager.modelsDir(context), name)
                    context.contentResolver.openInputStream(uri).use { input ->
                        requireNotNull(input) { "cannot open $uri" }
                        target.outputStream().use { output -> input.copyTo(output) }
                    }
                    target
                }
            }
            binding.downloadCard.isVisible = false
            result.onSuccess { file ->
                toast(getString(R.string.models_imported, file.name, humanSize(file.length())))
                refresh()
            }.onFailure { error ->
                AppLog.e("models", "import failed", error)
                toast(getString(R.string.models_import_failed, error.message ?: ""))
            }
        }
    }

    private fun queryName(uri: Uri): String? = runCatching {
        requireContext().contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
        }
    }.getOrNull()

    // -- hub search ---------------------------------------------------------

    /**
     * Asks the hub the user picked for repositories matching the box. Only called
     * from the button, the keyboard's search key, and the "GGUF only" switch.
     */
    private fun runSearch() {
        val query = binding.searchInput.text?.toString()?.trim().orEmpty()
        if (query.isEmpty()) {
            toast(getString(R.string.models_search_query))
            return
        }
        val source = searchSource
        val byName = sort == HubSort.NAME
        val ggufOnly = binding.ggufOnly.isChecked
        binding.searchBusy.isVisible = true
        binding.searchEmpty.isVisible = false
        viewLifecycleOwner.lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { Hub.search(source, query, sort, ggufOnly) }
            }
            // The user may have switched tabs while the hub thought about it.
            if (_binding == null) return@launch
            binding.searchBusy.isVisible = false
            outcome
                .onSuccess { repos ->
                    hubAdapter.submitList(repos)
                    binding.searchEmpty.isVisible = repos.isEmpty()
                    AppLog.i("models", "hub search '$query' $source${if (byName) " name" else ""} -> ${repos.size}")
                }
                .onFailure { error ->
                    AppLog.w("models", "hub search failed: ${error.message}")
                    hubAdapter.submitList(emptyList())
                    binding.searchEmpty.isVisible = true
                    toast(getString(R.string.models_search_failed, error.message ?: "network"))
                }
        }
    }

    /** Lists the `.gguf` quants inside one repository and offers each for download. */
    private fun listFiles(repo: HubRepo) {
        val context = requireContext()
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(repo.id)
            .setMessage(R.string.models_search_loading_files)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        viewLifecycleOwner.lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) { runCatching { Hub.files(repo) } }
            if (!dialog.isShowing) return@launch
            dialog.dismiss()
            outcome.onSuccess { files ->
                if (files.isEmpty()) {
                    toast(getString(R.string.models_search_no_files))
                    return@onSuccess
                }
                val labels = files.map { file ->
                    val kind = if (file.fileName.contains("mmproj", true)) {
                        "  ·  vision add-on"
                    } else {
                        ""
                    }
                    "${file.fileName}  —  ${file.prettySize}$kind"
                }
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle(getString(R.string.models_search_files_title, repo.id))
                    .setItems(labels.toTypedArray()) { _, which ->
                        val file = files[which]
                        startDownload(file.urls, file.fileName, file.path)
                    }
                    .show()
            }.onFailure { error ->
                toast(getString(R.string.models_search_failed, error.message ?: "network"))
            }
        }
    }

    /** 1287434 becomes 1.3M — download counts, so not [humanSize]. */
    private fun compact(value: Long): String = when {
        value >= 1_000_000 -> "%.1fM".format(value / 1_000_000.0)
        value >= 1_000 -> "%.0fk".format(value / 1_000.0)
        else -> value.toString()
    }

    private fun toast(message: String) {
        Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
