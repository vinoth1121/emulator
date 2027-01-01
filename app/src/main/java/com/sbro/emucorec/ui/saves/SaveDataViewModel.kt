// SPDX-FileCopyrightText: 2026 EmuCore Team
// SPDX-License-Identifier: GPL-2.0-or-later

package com.sbro.emucorec.ui.saves

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.sbro.emucorec.data.SaveDataBulkImportResult
import com.sbro.emucorec.data.SaveDataImportResult
import com.sbro.emucorec.data.SaveDataRepository
import com.sbro.emucorec.data.Ps3SaveDataEntry
import com.sbro.emucorec.data.Ps3SaveDataTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SaveDataUiState(
    val saves: List<Ps3SaveDataEntry> = emptyList(),
    val totalSaveCount: Int = 0,
    val query: String = "",
    val isLoading: Boolean = true,
    val hasLoadedOnce: Boolean = false,
    val busySaveId: String? = null,
    val bulkBusy: Boolean = false,
    val focusTarget: Ps3SaveDataTarget? = null
)

class SaveDataViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = SaveDataRepository()
    @Volatile
    private var allSaves: List<Ps3SaveDataEntry> = emptyList()
    private var refreshJob: Job? = null

    private val _uiState = MutableStateFlow(SaveDataUiState())
    val uiState: StateFlow<SaveDataUiState> = _uiState.asStateFlow()

    init {
        refresh()
    }

    fun refresh(focusTitleId: String? = null) {
        val context = getApplication<Application>()
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isLoading = true) }
            val loaded = runCatching {
                val focusTarget = focusTitleId?.let { repository.targetForTitleId(context, it) }
                val saves = repository.list(context)
                saves to focusTarget
            }.getOrElse { error ->
                Log.e("SaveDataViewModel", "Save data scan failed", error)
                allSaves to _uiState.value.focusTarget
            }
            allSaves = loaded.first
            _uiState.update { it.copy(focusTarget = loaded.second, hasLoadedOnce = true) }
            publishState()
        }
    }

    fun updateQuery(query: String) {
        _uiState.update { it.copy(query = query) }
        publishState()
    }

    fun delete(saveId: String, onComplete: (Boolean) -> Unit) {
        val context = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(busySaveId = saveId) }
            val deleted = try {
                runCatching { repository.delete(context, saveId) }
                    .getOrElse { error ->
                        Log.e("SaveDataViewModel", "Save data deletion failed", error)
                        false
                    }
                    .also { ok ->
                        if (ok) {
                            allSaves = runCatching { repository.list(context) }
                                .getOrElse { error ->
                                    Log.e("SaveDataViewModel", "Save data scan failed", error)
                                    allSaves
                                }
                            publishState()
                        }
                    }
            } finally {
                _uiState.update { if (it.busySaveId == saveId) it.copy(busySaveId = null) else it }
            }
            withContext(Dispatchers.Main) { onComplete(deleted) }
        }
    }

    fun exportSave(saveId: String, destination: Uri, onComplete: (Result<Unit>) -> Unit) {
        val context = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(busySaveId = saveId) }
            val result = try {
                runCatching { repository.exportToZip(context, saveId, destination) }
                    .getOrElse { error ->
                        Log.e("SaveDataViewModel", "Save data export failed", error)
                        Result.failure(error)
                    }
            } finally {
                _uiState.update { if (it.busySaveId == saveId) it.copy(busySaveId = null) else it }
            }
            withContext(Dispatchers.Main) { onComplete(result) }
        }
    }

    fun importSave(source: Uri, targetSaveId: String?, onComplete: (SaveDataImportResult) -> Unit) {
        val context = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(busySaveId = targetSaveId) }
            val result = try {
                runCatching { repository.importFromZip(context, source, targetSaveId) }
                    .getOrElse { error ->
                        Log.e("SaveDataViewModel", "Save data import failed", error)
                        SaveDataImportResult.Failure(error)
                    }
                    .also {
                        allSaves = runCatching { repository.list(context) }
                            .getOrElse { error ->
                                Log.e("SaveDataViewModel", "Save data scan failed", error)
                                allSaves
                            }
                        publishState()
                    }
            } finally {
                _uiState.update { if (it.busySaveId == targetSaveId) it.copy(busySaveId = null) else it }
            }
            withContext(Dispatchers.Main) { onComplete(result) }
        }
    }

    fun exportAllSaves(destination: Uri, onComplete: (Result<Int>) -> Unit) {
        val context = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(bulkBusy = true) }
            val result = try {
                runCatching { repository.exportAllToZip(context, destination) }
                    .getOrElse { error ->
                        Log.e("SaveDataViewModel", "Save data bulk export failed", error)
                        Result.failure(error)
                    }
            } finally {
                _uiState.update { it.copy(bulkBusy = false) }
            }
            withContext(Dispatchers.Main) { onComplete(result) }
        }
    }

    fun restoreAllSaves(source: Uri, onComplete: (SaveDataBulkImportResult) -> Unit) {
        val context = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(bulkBusy = true) }
            val result = try {
                runCatching { repository.importAllFromZip(context, source) }
                    .getOrElse { error ->
                        Log.e("SaveDataViewModel", "Save data bulk restore failed", error)
                        SaveDataBulkImportResult.Failure(error)
                    }
                    .also {
                        allSaves = runCatching { repository.list(context) }
                            .getOrElse { error ->
                                Log.e("SaveDataViewModel", "Save data scan failed", error)
                                allSaves
                            }
                        publishState()
                    }
            } finally {
                _uiState.update { it.copy(bulkBusy = false) }
            }
            withContext(Dispatchers.Main) { onComplete(result) }
        }
    }

    private fun publishState() {
        val snapshot = allSaves
        _uiState.update { state ->
            val query = state.query.trim()
            val focusTarget = state.focusTarget
            val scopedSaves = if (focusTarget != null) {
                snapshot.filter { it.saveId == focusTarget.saveId || it.titleId == focusTarget.titleId }
            } else {
                snapshot
            }
            val filtered = scopedSaves.filter { save ->
                query.isBlank() ||
                    save.title.contains(query, ignoreCase = true) ||
                    save.saveId.contains(query, ignoreCase = true) ||
                    save.titleId?.contains(query, ignoreCase = true) == true
            }
            state.copy(
                saves = filtered,
                totalSaveCount = snapshot.size,
                isLoading = false
            )
        }
    }
}

