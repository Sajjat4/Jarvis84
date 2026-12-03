package com.jarvis.assistant.data.memory

import kotlinx.coroutines.flow.Flow

class MemoryRepository(private val memoryDao: MemoryDao) {

    @Volatile
    private var hotMemoriesCache: List<MemoryEntity>? = null

    fun getAllMemoriesFlow(): Flow<List<MemoryEntity>> = memoryDao.getAllMemoriesFlow()

    suspend fun getAllMemories(): List<MemoryEntity> {
        val loaded = memoryDao.getAllMemories()
        hotMemoriesCache = loaded
        return loaded
    }

    /**
     * Lock-free hot in-memory read (~0ms) used by recall queries and system context building.
     * Falls back to SQLite only on first cold call before warm cache is populated.
     */
    suspend fun getAllMemoriesFast(): List<MemoryEntity> {
        return hotMemoriesCache ?: getAllMemories()
    }

    fun peekHotMemories(): List<MemoryEntity>? = hotMemoriesCache

    fun getMemoriesByCategoryFlow(category: String): Flow<List<MemoryEntity>> {
        return if (category == "All") {
            memoryDao.getAllMemoriesFlow()
        } else {
            memoryDao.getMemoriesByCategoryFlow(category)
        }
    }

    fun searchMemoriesFlow(query: String): Flow<List<MemoryEntity>> = memoryDao.searchMemoriesFlow(query)

    suspend fun searchMemories(query: String): List<MemoryEntity> = memoryDao.searchMemories(query)

    suspend fun saveMemory(
        rawText: String,
        category: String = MemoryEntity.CATEGORY_NOTES,
        key: String = "",
        value: String = ""
    ): Long {
        val calculatedKey = key.ifBlank {
            rawText.take(30).trim()
        }
        val calculatedValue = value.ifBlank { rawText }

        val entity = MemoryEntity(
            category = category,
            key = calculatedKey,
            value = calculatedValue,
            rawText = rawText
        )
        val insertedId = memoryDao.insertMemory(entity)
        val updated = hotMemoriesCache?.toMutableList() ?: mutableListOf()
        updated.add(0, entity.copy(id = insertedId))
        hotMemoriesCache = updated
        return insertedId
    }

    suspend fun updateMemory(memory: MemoryEntity) {
        memoryDao.updateMemory(memory)
        hotMemoriesCache = hotMemoriesCache?.map { if (it.id == memory.id) memory else it }
    }

    suspend fun deleteMemoryById(id: Long) {
        memoryDao.deleteMemoryById(id)
        hotMemoriesCache = hotMemoriesCache?.filterNot { it.id == id }
    }

    suspend fun deleteMemoriesByKeyword(keyword: String): Int {
        val deleted = memoryDao.deleteMemoriesByKeyword(keyword)
        val clean = keyword.trim().lowercase()
        if (deleted > 0 && clean.isNotEmpty()) {
            hotMemoriesCache = hotMemoriesCache?.filterNot { m ->
                m.rawText.lowercase().contains(clean) ||
                    m.key.lowercase().contains(clean) ||
                    m.value.lowercase().contains(clean)
            }
        }
        return deleted
    }

    suspend fun clearAll() {
        memoryDao.clearAllMemories()
        hotMemoriesCache = emptyList()
    }
}
