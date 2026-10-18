package com.cycleuser.assistant.ui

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
import com.cycleuser.assistant.R
import com.cycleuser.assistant.agent.AgentRuntime
import com.cycleuser.assistant.databinding.FragmentModelsBinding
import com.cycleuser.assistant.llm.DownloadHub
import com.cycleuser.assistant.llm.LocalModel
import com.cycleuser.assistant.llm.ModelManager
import com.cycleuser.assistant.llm.humanSize
import com.cycleuser.assistant.util.AppLog
import com.cycleuser.assistant.util.Prefs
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
    private var local: List<LocalModel> = emptyList()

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

        binding.localList.layoutManager = LinearLayoutManager(requireContext())
        binding.localList.adapter = localAdapter
        binding.remoteList.layoutManager = LinearLayoutManager(requireContext())
        binding.remoteList.adapter = remoteAdapter

        binding.urlButton.setOnClickListener { downloadFromUrl() }
        binding.importButton.setOnClickListener { pickFile.launch(arrayOf("*/*")) }
        binding.downloadCancel.setOnClickListener {
            DownloadHub.cancel()
            binding.downloadCard.isVisible = false
        }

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
                                "Downloading ${state.fileName}… ${state.percent}%" +
                                    "  (${humanSize(state.bytesDone)} / ${humanSize(state.bytesTotal)})" +
                                    if (state.urlIndex > 0) "  [mirror ${state.urlIndex + 1}]" else ""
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

    private fun refresh() {
        val context = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            local = withContext(Dispatchers.IO) { ModelManager.listLocal(context) }
            localAdapter.submitList(local)
            binding.emptyHint.isVisible = local.isEmpty()
            remoteAdapter.notifyDataSetChanged()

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
        binding.bundledProgress.isVisible = true
        binding.bundledHint.isVisible = true
        viewLifecycleOwner.lifecycleScope.launch {
            val path = ModelManager.provisionBundled(context) { done, total ->
                binding.bundledProgress.isIndeterminate = total <= 0
                if (total > 0) {
                    val percent = ((done * 100) / total).toInt().coerceIn(0, 100)
                    binding.bundledProgress.setProgressCompat(percent, true)
                    binding.bundledHint.text = "Unpacking… $percent%"
                }
            }
            binding.bundledProgress.isVisible = false
            binding.bundledHint.isVisible = false
            if (path != null) {
                prefs.modelPath = path
                toast("Bundled model ready")
            }
            refresh()
        }
    }

    private fun useModel(model: LocalModel, quiet: Boolean = false) {
        if (prefs.modelPath == model.path) return
        prefs.modelPath = model.path
        AgentRuntime.unload()
        AgentRuntime.refreshTools()
        if (!quiet) toast("${model.displayName} will load on the next request")
        refresh()
    }

    private fun confirmDelete(model: LocalModel) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(model.displayName)
            .setMessage("Delete ${model.prettySize} from this device?")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.models_delete) { _, _ ->
                if (ModelManager.delete(model)) {
                    if (prefs.modelPath == model.path) {
                        prefs.modelPath = null
                        AgentRuntime.unload()
                    }
                    toast("deleted")
                    refresh()
                } else {
                    toast("could not delete")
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
            toast("Could not understand that link. Paste a direct .gguf URL.")
            return
        }
        startDownload(urls, ModelManager.fileNameFor(urls.first()), input.take(40))
        binding.urlInput.setText("")
    }

    private fun startDownload(urls: List<String>, fileName: String, label: String) {
        if (DownloadHub.running) {
            toast("A download is already running.")
            return
        }
        AppLog.i("models", "downloading $label -> $fileName from ${urls.first()}")
        DownloadHub.start(requireContext(), urls, fileName) { file ->
            if (file != null) {
                activity?.runOnUiThread { refresh() }
            }
        }
    }

    private fun importFile(uri: Uri) {
        val context = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            binding.downloadCard.isVisible = true
            binding.downloadLabel.text = "Copying…"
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
                toast("imported ${file.name} (${humanSize(file.length())})")
                refresh()
            }.onFailure { error ->
                AppLog.e("models", "import failed", error)
                toast("import failed: ${error.message}")
            }
        }
    }

    private fun queryName(uri: Uri): String? = runCatching {
        requireContext().contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
        }
    }.getOrNull()

    private fun toast(message: String) {
        Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
