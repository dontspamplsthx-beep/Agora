#!/usr/bin/env python3
"""Fork patch applier (settings+context plumbing, browser tool registration).

Idempotent: each insertion is skipped when its marker text is already present.
Any missing or non-unique anchor aborts without writing anything.
"""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]

def edit(rel: str, anchor: str, addition: str) -> None:
    p = ROOT / rel
    s = p.read_text(encoding="utf-8")
    if addition.strip() in s:
        return
    count = s.count(anchor)
    if count != 1:
        raise SystemExit(f"anchor count={count} in {rel}: {anchor[:90]!r}")
    s = s.replace(anchor, anchor + addition, 1)
    p.write_text(s, encoding="utf-8")

SCHEMA = "app/src/main/java/com/newoether/agora/data/SettingsPreferenceSchema.kt"
edit(
    SCHEMA,
    'internal val WEB_SEARCH_ENABLED = booleanPreferencesKey("web_search_enabled")\n',
    '// Fork additions: model fallback chain and built-in browser tool (both off by default).\n'
    'internal val FALLBACK_MODELS_ENABLED = booleanPreferencesKey("fork_fallback_models_enabled")\n'
    'internal val FALLBACK_MODEL_IDS = stringPreferencesKey("fork_fallback_model_ids")\n'
    'internal val BROWSER_TOOL_ENABLED = booleanPreferencesKey("fork_browser_tool_enabled")\n',
)

SM = "app/src/main/java/com/newoether/agora/data/SettingsManager.kt"
edit(
    SM,
    '    val webSearchEnabled: Flow<Boolean> = context.dataStore.data.map { it[WEB_SEARCH_ENABLED] ?: true }\n',
    '    val fallbackModelsEnabled: Flow<Boolean> = context.dataStore.data.map { it[FALLBACK_MODELS_ENABLED] ?: false }\n'
    '    val fallbackModelIds: Flow<List<String>> = context.dataStore.data.map { preferences ->\n'
    '        (preferences[FALLBACK_MODEL_IDS] ?: "").split(\'\\n\').map { it.trim() }.filter { it.isNotEmpty() }\n'
    '    }\n'
    '    val browserToolEnabled: Flow<Boolean> = context.dataStore.data.map { it[BROWSER_TOOL_ENABLED] ?: false }\n',
)
edit(
    SM,
    '    suspend fun saveWebSearchEnabled(enabled: Boolean) {\n'
    '        context.dataStore.edit { it[WEB_SEARCH_ENABLED] = enabled }\n'
    '    }\n',
    '    suspend fun saveFallbackModelsEnabled(enabled: Boolean) {\n'
    '        context.dataStore.edit { it[FALLBACK_MODELS_ENABLED] = enabled }\n'
    '    }\n'
    '    suspend fun saveFallbackModelIds(ids: List<String>) {\n'
    '        context.dataStore.edit { it[FALLBACK_MODEL_IDS] = ids.joinToString("\\n") }\n'
    '    }\n'
    '    suspend fun saveBrowserToolEnabled(enabled: Boolean) {\n'
    '        context.dataStore.edit { it[BROWSER_TOOL_ENABLED] = enabled }\n'
    '    }\n',
)

SR = "app/src/main/java/com/newoether/agora/data/repository/SettingsRepository.kt"
edit(
    SR,
    '    val webSearchEnabled: StateFlow<Boolean> = publication.hot(settingsManager.webSearchEnabled, false)\n',
    '    val fallbackModelsEnabled: StateFlow<Boolean> = publication.hot(settingsManager.fallbackModelsEnabled, false)\n'
    '    val fallbackModelIds: StateFlow<List<String>> = publication.hot(settingsManager.fallbackModelIds, emptyList())\n'
    '    val browserToolEnabled: StateFlow<Boolean> = publication.hot(settingsManager.browserToolEnabled, false)\n',
)
edit(
    SR,
    '    fun setWebSearchEnabled(enabled: Boolean) = scope.launch { settingsManager.saveWebSearchEnabled(enabled) }\n',
    '    fun setFallbackModelsEnabled(enabled: Boolean) = scope.launch { settingsManager.saveFallbackModelsEnabled(enabled) }\n'
    '    fun setFallbackModelIds(ids: List<String>) = scope.launch { settingsManager.saveFallbackModelIds(ids) }\n'
    '    fun setBrowserToolEnabled(enabled: Boolean) = scope.launch { settingsManager.saveBrowserToolEnabled(enabled) }\n',
)

GC = "core/contracts/src/main/java/com/newoether/agora/viewmodel/GenerationContext.kt"
edit(
    GC,
    '    val webSearchEnabled: Boolean = false,\n',
    '    /** Fork: built-in WebView browser tool enabled for this Run (off by default). */\n'
    '    val browserEnabled: Boolean = false,\n'
    '    /** Fork: automatic fallback chain when the selected model is unavailable. */\n'
    '    val fallbackEnabled: Boolean = false,\n'
    '    val fallbackModelIds: List<String> = emptyList(),\n',
)

RB = "app/src/main/java/com/newoether/agora/viewmodel/GenerationRequestBuilder.kt"
edit(
    RB,
    '            webSearchEnabled = effectiveSettings.webSearchEnabled ?: settings.webSearchEnabled.value,\n',
    '            browserEnabled = settings.browserToolEnabled.value,\n'
    '            fallbackEnabled = settings.fallbackModelsEnabled.value,\n'
    '            fallbackModelIds = settings.fallbackModelIds.value,\n',
)

STG = "app/src/main/java/com/newoether/agora/tool/SessionToolGroup.kt"
edit(
    STG,
    '    WEB("web", linked = true),\n',
    '    BROWSER("browser", linked = true),\n',
)
edit(
    STG,
    '            is WebSearchToolProvider -> WEB\n',
    '            is BrowserToolProvider -> BROWSER\n',
)
edit(
    STG,
    '    SessionToolGroup.WEB -> context.webSearchEnabled\n',
    '    SessionToolGroup.BROWSER -> context.browserEnabled\n',
)

GTE = "app/src/main/java/com/newoether/agora/viewmodel/GenerationToolExecutor.kt"
edit(
    GTE,
    'import com.newoether.agora.tool.BuiltInToolNames\n',
    'import com.newoether.agora.tool.BrowserToolProvider\n',
)
edit(
    GTE,
    '                    WebSearchToolProvider(),\n',
    '                    BrowserToolProvider(app),\n',
)

print("fork patch applied")
