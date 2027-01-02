package ru.local.shmel_tv

internal object SingBoxConfig {
    fun create(settings: ProxySettings): String {
        require(settings.host.isNotBlank()) { "Адрес прокси не задан" }
        require(settings.port in 1..65535) { "Некорректный порт прокси" }
        require(settings.username.isBlank() == settings.password.isBlank()) {
            "Укажите оба поля: имя пользователя и пароль"
        }

        val outboundType = when (settings.protocol) {
            "HTTP", "HTTPS" -> "http"
            "SOCKS5" -> "socks"
            else -> throw IllegalArgumentException("Неподдерживаемый протокол прокси")
        }
        val outboundFields = mutableListOf(
            "\"type\":${quote(outboundType)}",
            "\"tag\":\"proxy\"",
            "\"server\":${quote(settings.host)}",
            "\"server_port\":${settings.port}"
        )
        if (settings.username.isNotBlank()) {
            outboundFields += "\"username\":${quote(settings.username)}"
            outboundFields += "\"password\":${quote(settings.password)}"
        }
        if (settings.protocol == "SOCKS5") {
            outboundFields += "\"network\":\"tcp\""
        }
        if (settings.protocol == "HTTPS") {
            val serverName = if (
                ProxyBridge.parseLiteralIPv4(settings.host) == null &&
                !settings.host.contains(':')
            ) {
                ",\"server_name\":${quote(settings.host)}"
            } else {
                ""
            }
            outboundFields += "\"tls\":{\"enabled\":true$serverName}"
        }

        val appRouting = if (settings.perAppRoutingEnabled) {
            val applications = settings.tunneledApps
                .filter { it.isNotBlank() && it != APP_ID }
                .sorted()
            require(applications.isNotEmpty()) {
                "Выберите хотя бы одно приложение для туннелирования"
            }
            "\"include_package\":${stringArray(applications)}"
        } else {
            "\"exclude_package\":[${quote(APP_ID)}]"
        }

        return """
            {
              "log":{"level":"warn"},
              "dns":{
                "servers":[{"type":"local","tag":"system-dns"}],
                "final":"system-dns",
                "reverse_mapping":true,
                "strategy":"prefer_ipv4"
              },
              "inbounds":[
                {
                  "type":"tun",
                  "tag":"tun-in",
                  "address":["10.8.0.1/30"],
                  "mtu":1500,
                  "auto_route":true,
                  "dns_mode":"disabled",
                  "stack":"system",
                  $appRouting
                }
              ],
              "outbounds":[
                {"type":"direct","tag":"dns-direct"},
                ${outboundFields.joinToString(",", "{", "}")}
              ],
              "route":{
                "rules":[
                  {"port":[53,853],"action":"route","outbound":"dns-direct"},
                  {"network":"udp","port":443,"action":"reject","method":"reply"}
                ],
                "auto_detect_interface":true,
                "final":"proxy"
              }
            }
        """.trimIndent()
    }

    private const val APP_ID = "ru.local.shmel_tv"

    private fun stringArray(values: List<String>): String =
        values.joinToString(",", "[", "]", transform = ::quote)

    private fun quote(value: String): String = buildString {
        append('"')
        value.forEach { character ->
            when (character) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000c' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (character.code < 0x20) {
                    append("\\u%04x".format(character.code))
                } else {
                    append(character)
                }
            }
        }
        append('"')
    }
}
