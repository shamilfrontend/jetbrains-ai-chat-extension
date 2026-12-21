package ru.transitcard.aichat.mcp

/**
 * Окружение для stdio MCP-серверов: не наследуем весь process.env.
 * Помимо базовых переменных ОС пробрасываем прокси/TLS и кеш-каталоги,
 * иначе корпоративные mcp-atlassian и uvx ломаются.
 */
object McpEnvironment {
    private val baseAllowlist = listOf(
        "PATH", "Path", "HOME", "USER", "LOGNAME", "TMPDIR", "TEMP", "TMP",
        "LANG", "LC_ALL", "LC_CTYPE", "TERM", "COLORTERM", "SHELL",
        "SystemRoot", "COMSPEC", "PATHEXT", "USERPROFILE", "APPDATA",
        "LOCALAPPDATA", "ProgramFiles", "ProgramFiles(x86)", "SystemDrive",
        "NODE_OPTIONS",
    )

    private val corporateAllowlist = listOf(
        // прокси и TLS
        "HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY", "ALL_PROXY",
        "http_proxy", "https_proxy", "no_proxy", "all_proxy",
        "SSL_CERT_FILE", "SSL_CERT_DIR", "REQUESTS_CA_BUNDLE", "CURL_CA_BUNDLE",
        "NODE_EXTRA_CA_CERTS", "PIP_CERT",
        // uv / python кеши и индексы
        "UV_CACHE_DIR", "UV_TOOL_DIR", "UV_PYTHON_INSTALL_DIR", "UV_PYTHON_BIN_DIR",
        "UV_INDEX_URL", "UV_DEFAULT_INDEX", "UV_NATIVE_TLS", "UV_INSECURE_HOST",
        "PIP_INDEX_URL", "PIP_TRUSTED_HOST",
        // XDG каталоги
        "XDG_CACHE_HOME", "XDG_CONFIG_HOME", "XDG_DATA_HOME", "XDG_RUNTIME_DIR",
    )

    val allowlist: List<String> = baseAllowlist + corporateAllowlist

    fun buildEnv(
        processEnv: Map<String, String>,
        serverEnv: Map<String, String>,
    ): Map<String, String> {
        val result = linkedMapOf<String, String>()
        for (key in allowlist) {
            val value = processEnv[key]
            if (!value.isNullOrEmpty()) result[key] = value
        }
        // env из конфига сервера имеет приоритет
        result.putAll(serverEnv)
        return result
    }

    fun buildFromSystem(serverEnv: Map<String, String>): Map<String, String> =
        buildEnv(System.getenv(), serverEnv)
}
