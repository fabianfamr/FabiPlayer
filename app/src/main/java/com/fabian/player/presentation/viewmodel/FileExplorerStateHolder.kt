package com.fabian.player.presentation.viewmodel

import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import com.fabian.player.data.preferences.UserPreferencesRepository
import com.fabian.player.utils.DirectoryRuleResolver
import com.fabian.player.utils.StorageInfo
import com.fabian.player.utils.StorageUtils
import com.fabian.player.utils.buildLocalAudioSelection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

data class DirectoryEntry(
    val file: File,
    val directAudioCount: Int,
    val totalAudioCount: Int,
    val canonicalPath: String,
    val displayName: String? = null,
    val isBlocked: Boolean = false
)

internal data class RawDirectoryEntry(
    val file: File,
    val directAudioCount: Int,
    val totalAudioCount: Int,
    val canonicalPath: String,
    val displayName: String? = null
)

internal fun mergeDirectoryEntryLists(
    filesystemEntries: List<RawDirectoryEntry>,
    mediaStoreEntries: List<RawDirectoryEntry>
): List<RawDirectoryEntry> {
    val merged = linkedMapOf<String, RawDirectoryEntry>()

    filesystemEntries.forEach { entry ->
        merged[entry.canonicalPath] = entry
    }

    mediaStoreEntries.forEach { mediaEntry ->
        val existing = merged[mediaEntry.canonicalPath]
        merged[mediaEntry.canonicalPath] =
            if (existing == null) {
                mediaEntry
            } else {
                mediaEntry.copy(displayName = mediaEntry.displayName ?: existing.displayName)
            }
    }

    return merged.values.sortedWith(compareBy({ it.file.name.lowercase() }))
}

private data class MediaStoreDirectoryIndex(
    val childrenByParent: Map<String, Set<String>>,
    val directAudioCountByPath: Map<String, Int>,
    val totalAudioCountByPath: Map<String, Int>
)

@OptIn(ExperimentalCoroutinesApi::class)
class FileExplorerStateHolder(
    private val userPreferencesRepository: UserPreferencesRepository,
    private val scope: CoroutineScope,
    private val context: Context,
    initialRoot: File = Environment.getExternalStorageDirectory()
) {

    private var visibleRoot: File = initialRoot
    private var rootCanonicalPath: String = normalizePath(visibleRoot)

    private val _availableStorages = MutableStateFlow<ImmutableList<StorageInfo>>(persistentListOf())
    val availableStorages: StateFlow<ImmutableList<StorageInfo>> = _availableStorages.asStateFlow()

    private val _selectedStorageIndex = MutableStateFlow(0)
    val selectedStorageIndex: StateFlow<Int> = _selectedStorageIndex.asStateFlow()

    private val directoryChildrenCache = ConcurrentHashMap<String, List<RawDirectoryEntry>>()
    private val prefetchedDirectoryKeys = ConcurrentHashMap.newKeySet<String>()
    private val resolvedDirectoryKeys = ConcurrentHashMap.newKeySet<String>()

    private val _currentPath = MutableStateFlow(visibleRoot)
    val currentPath: StateFlow<File> = _currentPath.asStateFlow()

    private val _rawCurrentDirectoryChildren = MutableStateFlow<List<RawDirectoryEntry>>(emptyList())

    private val _allowedDirectories = MutableStateFlow<Set<String>>(emptySet())
    val allowedDirectories: StateFlow<Set<String>> = _allowedDirectories.asStateFlow()

    private val _blockedDirectories = MutableStateFlow<Set<String>>(emptySet())
    val blockedDirectories: StateFlow<Set<String>> = _blockedDirectories.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _isPrimingExplorer = MutableStateFlow(false)
    val isPrimingExplorer: StateFlow<Boolean> = _isPrimingExplorer.asStateFlow()

    private val _isExplorerReady = MutableStateFlow(false)
    val isExplorerReady: StateFlow<Boolean> = _isExplorerReady.asStateFlow()

    private val _isCurrentDirectoryResolved = MutableStateFlow(false)
    val isCurrentDirectoryResolved: StateFlow<Boolean> = _isCurrentDirectoryResolved.asStateFlow()

    private val _currentDirectoryChildren = MutableStateFlow<ImmutableList<DirectoryEntry>>(persistentListOf())
    val currentDirectoryChildren: StateFlow<ImmutableList<DirectoryEntry>> = _currentDirectoryChildren.asStateFlow()

    // Flat list of every folder under the current storage root that directly holds audio,
    // so exclusions can be toggled without drilling through the tree.
    private val _rawAllAudioFolders = MutableStateFlow<List<RawDirectoryEntry>>(emptyList())
    private val _allAudioFolders = MutableStateFlow<ImmutableList<DirectoryEntry>>(persistentListOf())
    val allAudioFolders: StateFlow<ImmutableList<DirectoryEntry>> = _allAudioFolders.asStateFlow()

    private val _isLoadingAllAudioFolders = MutableStateFlow(false)
    val isLoadingAllAudioFolders: StateFlow<Boolean> = _isLoadingAllAudioFolders.asStateFlow()
    private var allAudioFoldersJob: Job? = null
    private var allAudioFoldersGeneration = 0

    private val mapperDispatcher = Dispatchers.Default
    private val loadMutex = Mutex()
    private val mediaStoreIndexMutex = Mutex()
    private var loadJob: Job? = null
    @Volatile
    private var mediaStoreDirectoryIndex: MediaStoreDirectoryIndex? = null

    companion object {
        private const val PREFETCH_CHILDREN_LIMIT = 8
        private const val UNKNOWN_AUDIO_COUNT = -1
    }

    init {
        refreshAvailableStorages()

        combine(
            userPreferencesRepository.allowedDirectoriesFlow,
            userPreferencesRepository.blockedDirectoriesFlow
        ) { allowed, blocked ->
            Pair(allowed, blocked)
        }
            .onEach { (allowed, blocked) ->
                _allowedDirectories.value = allowed.map(::normalizePath).toSet()
                _blockedDirectories.value = blocked.map(::normalizePath).toSet()
            }
            .launchIn(scope)

        combine(
            _rawCurrentDirectoryChildren,
            _allowedDirectories,
            _blockedDirectories
        ) { rawEntries, allowed, blocked ->
            Triple(rawEntries, allowed, blocked)
        }
            .mapLatest { (rawEntries, allowed, blocked) ->
                val resolver = DirectoryRuleResolver(allowed, blocked)
                rawEntries.map { raw ->
                    DirectoryEntry(
                        file = raw.file,
                        directAudioCount = raw.directAudioCount,
                        totalAudioCount = raw.totalAudioCount,
                        canonicalPath = raw.canonicalPath,
                        displayName = raw.displayName,
                        isBlocked = resolver.isBlocked(raw.canonicalPath)
                    )
                }
            }
            .flowOn(mapperDispatcher)
            .onEach {
                _currentDirectoryChildren.value = it.toImmutableList()
            }.launchIn(scope)

        combine(
            _rawAllAudioFolders,
            _allowedDirectories,
            _blockedDirectories
        ) { rawEntries, allowed, blocked ->
            val resolver = DirectoryRuleResolver(allowed, blocked)
            rawEntries.map { raw ->
                DirectoryEntry(
                    file = raw.file,
                    directAudioCount = raw.directAudioCount,
                    totalAudioCount = raw.totalAudioCount,
                    canonicalPath = raw.canonicalPath,
                    displayName = raw.displayName,
                    isBlocked = resolver.isBlocked(raw.canonicalPath)
                )
            }.toImmutableList()
        }
            .flowOn(mapperDispatcher)
            .onEach { _allAudioFolders.value = it }
            .launchIn(scope)
    }

    fun refreshAvailableStorages() {
        _availableStorages.value = StorageUtils.getAvailableStorages(context).toImmutableList()
        if (_selectedStorageIndex.value >= _availableStorages.value.size) {
            _selectedStorageIndex.value = 0
        }
    }

    fun selectStorage(index: Int) {
        val storages = _availableStorages.value
        if (index < 0 || index >= storages.size) return

        _selectedStorageIndex.value = index
        val selectedStorage = storages[index]

        visibleRoot = selectedStorage.path
        rootCanonicalPath = normalizePath(visibleRoot)
        _currentPath.value = visibleRoot

        loadDirectory(visibleRoot, updatePath = true, forceRefresh = false)
        if (_rawAllAudioFolders.value.isNotEmpty() || allAudioFoldersJob?.isActive == true) {
            loadAllAudioFolders()
        }
    }

    /**
     * Builds the flat "all subfolders" list from the MediaStore audio index: every folder
     * below the selected storage root that directly contains at least one track.
     */
    fun loadAllAudioFolders(forceRefresh: Boolean = false): Job {
        allAudioFoldersJob?.cancel()
        val generation = ++allAudioFoldersGeneration
        if (forceRefresh || _rawAllAudioFolders.value.isEmpty()) {
            _isLoadingAllAudioFolders.value = true
        }
        val root = rootCanonicalPath
        val job = scope.launch {
            try {
                val index = getOrBuildMediaStoreDirectoryIndex(forceRefresh)
                val entries = withContext(mapperDispatcher) {
                    index.directAudioCountByPath
                        .asSequence()
                        .filter { (path, count) -> count > 0 && (path == root || path.startsWith("$root/")) }
                        .map { (path, count) ->
                            RawDirectoryEntry(
                                file = File(path),
                                directAudioCount = count,
                                totalAudioCount = index.totalAudioCountByPath[path] ?: count,
                                canonicalPath = path
                            )
                        }
                        .sortedWith(compareBy({ it.file.name.lowercase() }, { it.canonicalPath.lowercase() }))
                        .toList()
                }
                _rawAllAudioFolders.value = entries
            } finally {
                // A cancelled older load must not clear the flag a newer one just raised.
                if (generation == allAudioFoldersGeneration) {
                    _isLoadingAllAudioFolders.value = false
                }
            }
        }
        allAudioFoldersJob = job
        return job
    }

    fun refreshCurrentDirectory(): Job {
        return loadDirectory(_currentPath.value, updatePath = false, forceRefresh = true)
    }

    fun loadDirectory(file: File, updatePath: Boolean = true, forceRefresh: Boolean = false): Job {
        loadJob?.cancel()
        val targetKey = normalizePath(file.path)
        if (updatePath) {
            _currentPath.value = file
        }
        if (forceRefresh || !directoryChildrenCache.containsKey(targetKey)) {
            _isLoading.value = true
            _isCurrentDirectoryResolved.value = false
            _rawCurrentDirectoryChildren.value = emptyList()
        }
        val job = scope.launch {
            loadMutex.withLock {
                loadDirectoryInternal(file, updatePath = updatePath, forceRefresh = forceRefresh)
            }
        }
        loadJob = job
        return job
    }

    fun primeExplorerRoot(): Job? {
        val cachedRootEntries = directoryChildrenCache[rootCanonicalPath]
        if (_isExplorerReady.value && !cachedRootEntries.isNullOrEmpty()) return null
        if (_isPrimingExplorer.value) return null

        _isPrimingExplorer.value = true
        _isLoading.value = true
        _isCurrentDirectoryResolved.value = false
        _rawCurrentDirectoryChildren.value = emptyList()
        return scope.launch {
            try {
                loadMutex.withLock {
                    loadDirectoryInternal(visibleRoot, updatePath = true, forceRefresh = false)
                }
            } finally {
                _isPrimingExplorer.value = false
            }
        }
    }

    fun openExplorerRoot(): Job {
        val cachedRootEntries = directoryChildrenCache[rootCanonicalPath]
        val shouldForceRefresh = cachedRootEntries.isNullOrEmpty()
        return loadDirectory(visibleRoot, updatePath = true, forceRefresh = shouldForceRefresh)
    }

    fun navigateUp() {
        val current = _currentPath.value
        val parent = current.parentFile ?: return
        val parentNormalized = normalizePath(parent.path)
        val isAboveRoot = !parentNormalized.startsWith(rootCanonicalPath)

        if (isAboveRoot || normalizePath(current.path) == rootCanonicalPath) {
            loadDirectory(visibleRoot)
        } else {
            loadDirectory(parent)
        }
    }

    suspend fun toggleDirectoryAllowed(file: File) {
        val currentAllowed = _allowedDirectories.value.toMutableSet()
        val currentBlocked = _blockedDirectories.value.toMutableSet()
        val path = normalizePath(file)

        val isEffectivelyBlocked = DirectoryRuleResolver(currentAllowed, currentBlocked).isBlocked(path)

        val isExplicitlyBlocked = currentBlocked.contains(path)

        if (isEffectivelyBlocked) {
            currentBlocked.remove(path)

            if (isExplicitlyBlocked) {
                currentAllowed.removeAll { it.startsWith("$path/") }
            }

            val resolver = DirectoryRuleResolver(currentAllowed, currentBlocked)
            if (resolver.isBlocked(path)) {
               currentAllowed.add(path)
            } else {
               currentAllowed.remove(path)
            }

            _allowedDirectories.value = currentAllowed
            _blockedDirectories.value = currentBlocked
            
            userPreferencesRepository.updateDirectorySelections(currentAllowed, currentBlocked)
            return
        }

        currentBlocked.removeAll { it.startsWith("$path/") }
        currentAllowed.removeAll { it == path || it.startsWith("$path/") }
        
        currentBlocked.add(path)

        _allowedDirectories.value = currentAllowed
        _blockedDirectories.value = currentBlocked

        userPreferencesRepository.updateDirectorySelections(currentAllowed, currentBlocked)
    }

    private suspend fun loadDirectoryInternal(file: File, updatePath: Boolean, forceRefresh: Boolean) {
        val target = withContext(Dispatchers.IO) {
            if (file.path == visibleRoot.path || file.isDirectory) file else visibleRoot
        }
        val targetKey = normalizePath(target.path)

        if (forceRefresh) {
            directoryChildrenCache.clear()
            prefetchedDirectoryKeys.clear()
            resolvedDirectoryKeys.clear()
            mediaStoreDirectoryIndex = null
        }

        if (updatePath) {
            _currentPath.value = target
        }

        val cachedEntries = if (!forceRefresh) {
            directoryChildrenCache[targetKey]
        } else null

        if (cachedEntries != null && (cachedEntries.isNotEmpty() || resolvedDirectoryKeys.contains(targetKey))) {
            _rawCurrentDirectoryChildren.value = cachedEntries
            _isLoading.value = false
            _isExplorerReady.value = true
            _isCurrentDirectoryResolved.value = true
            return
        }

        _isLoading.value = true
        _isCurrentDirectoryResolved.value = false
        _rawCurrentDirectoryChildren.value = emptyList()

        // Build (or reuse) the MediaStore audio index once in memory so folder browsing
        // avoids blocking per-folder FUSE listFiles() scans across non-audio directories.
        val index = getOrBuildMediaStoreDirectoryIndex(forceRefresh)
        val resultEntries = withContext(mapperDispatcher) {
            if (index.totalAudioCountByPath.isNotEmpty()) {
                computeDirectoryEntriesFromMediaStore(targetKey, index)
            } else {
                listImmediateDirectoryEntries(target, index)
            }
        }
        directoryChildrenCache[targetKey] = resultEntries
        resolvedDirectoryKeys.add(targetKey)

        _rawCurrentDirectoryChildren.value = resultEntries
        _isLoading.value = false
        _isExplorerReady.value = true
        _isCurrentDirectoryResolved.value = true
        prefetchChildDirectoriesFromIndex(resultEntries, index)
    }

    private suspend fun listImmediateDirectoryEntries(
        target: File,
        index: MediaStoreDirectoryIndex?
    ): List<RawDirectoryEntry> =
        withContext(Dispatchers.IO) {
            val resolvedIndex = index ?: mediaStoreDirectoryIndex
            runCatching {
                target.listFiles()
                    ?.asSequence()
                    ?.filter { it.isDirectory && !it.isHidden }
                    ?.mapNotNull { child ->
                        val childKey = normalizePath(child)
                        if (resolvedIndex != null &&
                            !resolvedIndex.totalAudioCountByPath.containsKey(childKey)
                        ) {
                            return@mapNotNull null
                        }
                        RawDirectoryEntry(
                            file = child,
                            directAudioCount = resolvedIndex?.directAudioCountByPath?.get(childKey)
                                ?: UNKNOWN_AUDIO_COUNT,
                            totalAudioCount = resolvedIndex?.totalAudioCountByPath?.get(childKey)
                                ?: UNKNOWN_AUDIO_COUNT,
                            canonicalPath = childKey
                        )
                    }
                    ?.sortedBy { it.file.name.lowercase() }
                    ?.toList()
                    ?: emptyList()
            }.getOrElse { emptyList() }
        }

    private fun computeDirectoryEntriesFromMediaStore(
        targetKey: String,
        index: MediaStoreDirectoryIndex
    ): List<RawDirectoryEntry> {
        val childPaths = index.childrenByParent[targetKey] ?: return emptyList()

        return childPaths
            .map { childPath ->
                RawDirectoryEntry(
                    file = File(childPath),
                    directAudioCount = index.directAudioCountByPath[childPath] ?: 0,
                    totalAudioCount = index.totalAudioCountByPath[childPath] ?: 0,
                    canonicalPath = childPath
                )
            }
            .sortedWith(compareBy { it.file.name.lowercase() })
    }

    private suspend fun getOrBuildMediaStoreDirectoryIndex(forceRefresh: Boolean): MediaStoreDirectoryIndex {
        if (!forceRefresh) {
            mediaStoreDirectoryIndex?.let { return it }
        }

        return mediaStoreIndexMutex.withLock {
            if (!forceRefresh) {
                mediaStoreDirectoryIndex?.let { return@withLock it }
            }

            val index = buildMediaStoreDirectoryIndex()
            mediaStoreDirectoryIndex = index
            index
        }
    }

    private suspend fun buildMediaStoreDirectoryIndex(): MediaStoreDirectoryIndex = withContext(Dispatchers.IO) {
        val rawStorages = _availableStorages.value.ifEmpty { StorageUtils.getAvailableStorages(context) }
        val storageRoots = rawStorages
            .map { normalizePath(it.path.path) }
            .sortedByDescending { it.length }

        if (storageRoots.isEmpty()) {
            return@withContext MediaStoreDirectoryIndex(
                childrenByParent = emptyMap(),
                directAudioCountByPath = emptyMap(),
                totalAudioCountByPath = emptyMap()
            )
        }

        val minDurationMs = userPreferencesRepository.minSongDurationFlow.first()
        val (selection, selectionArgs) = buildLocalAudioSelection(minDurationMs)
        val projection = arrayOf(MediaStore.Audio.Media.DATA)

        // Pass 1: Aggregate direct song counts by raw parent string with zero File allocations.
        val directAudioCountByPath = HashMap<String, Int>()
        context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            selectionArgs,
            null
        )?.use { cursor ->
            val dataIndex = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)
            while (cursor.moveToNext()) {
                val songPath = cursor.getString(dataIndex) ?: continue
                val lastSlash = songPath.lastIndexOf('/')
                if (lastSlash <= 0) continue
                val parentPath = normalizePath(songPath.substring(0, lastSlash))
                if (parentPath.contains("/.")) continue
                directAudioCountByPath[parentPath] = (directAudioCountByPath[parentPath] ?: 0) + 1
            }
        }

        // Pass 2: Propagate totals and parent->child links once per unique folder instead of per song.
        val childrenByParent = HashMap<String, LinkedHashSet<String>>()
        val totalAudioCountByPath = HashMap<String, Int>(directAudioCountByPath.size * 2)
        val validDirectAudioCountByPath = HashMap<String, Int>(directAudioCountByPath.size)

        for ((parentPath, directCount) in directAudioCountByPath) {
            val storageRoot = storageRoots.firstOrNull { parentPath == it || parentPath.startsWith("$it/") }
                ?: continue
            validDirectAudioCountByPath[parentPath] = directCount

            var currentPath = parentPath
            while (true) {
                totalAudioCountByPath[currentPath] = (totalAudioCountByPath[currentPath] ?: 0) + directCount
                if (currentPath == storageRoot) break

                val slashIndex = currentPath.lastIndexOf('/')
                if (slashIndex <= 0) break
                val parentOfCurrent = currentPath.substring(0, slashIndex)
                if (parentOfCurrent != storageRoot && !currentPath.startsWith("$storageRoot/")) break

                childrenByParent.getOrPut(parentOfCurrent) { LinkedHashSet() }.add(currentPath)
                currentPath = parentOfCurrent
            }
        }

        MediaStoreDirectoryIndex(
            childrenByParent = childrenByParent.mapValues { it.value.toSet() },
            directAudioCountByPath = validDirectAudioCountByPath,
            totalAudioCountByPath = totalAudioCountByPath
        )
    }

    private fun prefetchChildDirectoriesFromIndex(
        entries: List<RawDirectoryEntry>,
        index: MediaStoreDirectoryIndex
    ) {
        if (index.totalAudioCountByPath.isEmpty()) return
        entries.asSequence()
            .take(PREFETCH_CHILDREN_LIMIT)
            .forEach { entry ->
                val targetKey = entry.canonicalPath
                if (directoryChildrenCache.containsKey(targetKey)) return@forEach
                if (!prefetchedDirectoryKeys.add(targetKey)) return@forEach

                scope.launch(mapperDispatcher) {
                    try {
                        directoryChildrenCache[targetKey] = computeDirectoryEntriesFromMediaStore(targetKey, index)
                        resolvedDirectoryKeys.add(targetKey)
                    } catch (error: CancellationException) {
                        prefetchedDirectoryKeys.remove(targetKey)
                        throw error
                    }
                }
            }
    }

    fun isAtRoot(): Boolean = normalizePath(_currentPath.value.path) == rootCanonicalPath

    fun rootDirectory(): File = visibleRoot

    private fun normalizePath(file: File): String = normalizePath(file.path)
    private fun normalizePath(path: String): String {
        if (path.length <= 1) return path
        var end = path.length
        while (end > 1 && path[end - 1] == '/') {
            end--
        }
        return if (end == path.length) path else path.substring(0, end)
    }
}
