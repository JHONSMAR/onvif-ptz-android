package br.yoofree.app.ptz

import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList

/**
 * PTZ por ONVIF, no mesmo estilo do resto do app: SOAP montado na mao, sem
 * dependencia de biblioteca.
 *
 * Por que existe (firmware Gwell/Yoosee 40.x, testado em IPC / 40.01.27):
 *
 *  - o PTZ por RTSP (`SET_PARAMETER` com `Content-type: ptzCmd: LEFT`) responde
 *    200 OK e **nao move nada** — medido por diferenca de quadros, nao por codigo
 *    HTTP. O app ficou anos assim porque a camera nunca reclamou;
 *  - o unico canal que move de verdade e `ContinuousMove` no
 *    `/onvif/ptz_service` (porta 5000 nessa linha);
 *  - `ContinuousMove` anda **um passo e para sozinho**: nao existe `Stop`;
 *  - `GetStatus`, `GetNodes`, `RelativeMove` e `Stop` nao estao implementados:
 *    a camera **fecha a conexao** em vez de devolver fault. Por isso cliente
 *    que dependa deles conclui "PTZ nao suportado";
 *  - em varias chamadas ela age e derruba a conexao sem responder nada
 *    (`RemoteDisconnected`). Isso e sucesso, nao erro;
 *  - o XAddr anunciado nos capabilities aponta para o servico errado, entao os
 *    caminhos sao tentados na ordem abaixo, com o que responder primeiro indo
 *    para a frente da fila;
 *  - `|y| = 1.0` e aceito para cima e ignorado para baixo (assimetria do
 *    firmware): por isso o passo de tilt e 0.5, valor que funciona nos dois
 *    sentidos.
 *
 * Sentido dos sinais (conferido medindo o deslocamento do conteudo):
 *   x < 0 = esquerda, x > 0 = direita, y > 0 = cima, y < 0 = baixo.
 */
class OnvifPtz(private val host: String, private val profileToken: String = DEFAULT_TOKEN) {

    /** Como a chamada terminou. CLOSED conta como enviado. */
    private enum class Result { OK, CLOSED, UNREACHABLE }

    /** Ate quando nem tentar (evita 4 timeouts por toque com a camera fora). */
    @Volatile private var deadUntil = 0L

    // O que respondeu por ultimo vai para o comeco: os outros portais/caminhos
    // so sao tentados quando o preferido para de responder.
    private val endpoints = CopyOnWriteArrayList<String>().apply {
        for (port in PORTS) add("http://$host:$port/onvif/ptz_service")
    }

    /**
     * Manda um passo de movimento. [pan] e [tilt] ja vem com sinal e magnitude
     * (ver PAN_STEP/TILT_STEP). Retorna false so quando nenhum endpoint aceitou,
     * que e o sinal para o chamador cair no PTZ por RTSP.
     */
    fun move(pan: Double, tilt: Double): Boolean {
        // Camera fora do ar: nao repetir a ronda de portas a cada toque.
        if (System.currentTimeMillis() < deadUntil) return false
        val inner = buildString {
            append("<tptz:ProfileToken>").append(profileToken).append("</tptz:ProfileToken>")
            append("<tptz:Velocity><tt:PanTilt x='").append(fmt(pan))
                .append("' y='").append(fmt(tilt)).append("'/></tptz:Velocity>")
        }
        for (i in endpoints.indices) {
            when (post(endpoints[i], "ContinuousMove", inner)) {
                Result.OK, Result.CLOSED -> {
                    if (i > 0) {
                        // Preferido novo; se dois empatarem, o ultimo ganha.
                        endpoints.add(0, endpoints.removeAt(i))
                    }
                    return true
                }
                Result.UNREACHABLE -> Unit
            }
        }
        deadUntil = System.currentTimeMillis() + DEAD_BACKOFF_MS
        return false
    }

    private fun post(url: String, action: String, inner: String): Result {
        val body = envelope(action, inner).toByteArray(Charsets.UTF_8)
        var conn: HttpURLConnection? = null
        var sent = false
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/soap+xml; charset=utf-8")
                setRequestProperty("SOAPAction", "http://www.onvif.org/ver20/ptz/wsdl/$action")
            }
            conn.outputStream.use { it.write(body) }
            sent = true
            val code = conn.responseCode
            runCatching { conn.errorStream?.close() }
            if (code in 200..299) Result.OK else Result.UNREACHABLE
        } catch (_: ConnectException) {
            Result.UNREACHABLE
        } catch (_: NoRouteToHostException) {
            Result.UNREACHABLE
        } catch (_: SocketTimeoutException) {
            // Timeout depois de escrever = a camera recebeu e nao respondeu
            // (acontece no tilt). Timeout ao conectar = porta fechada.
            if (sent) Result.CLOSED else Result.UNREACHABLE
        } catch (_: IOException) {
            // Conexao derrubada pela camera depois de receber o pedido.
            if (sent) Result.CLOSED else Result.UNREACHABLE
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun envelope(action: String, inner: String): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
            "<s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\"><s:Body>" +
            "<tptz:$action xmlns:tptz=\"http://www.onvif.org/ver20/ptz/wsdl\"" +
            " xmlns:tt=\"http://www.onvif.org/ver10/schema\">$inner</tptz:$action>" +
            "</s:Body></s:Envelope>"

    /** Formata sem depender de Locale (virgula decimal quebraria o XML). */
    private fun fmt(v: Double): String = String.format(java.util.Locale.US, "%.2f", v)

    companion object {
        private const val DEFAULT_TOKEN = "IPCProfilesToken0"
        private val PORTS = intArrayOf(5000, 80, 8080, 8000)
        private const val CONNECT_TIMEOUT_MS = 1500
        private const val READ_TIMEOUT_MS = 2500
        private const val DEAD_BACKOFF_MS = 5000L

        /** Passo de pan (largura do quadro por toque). Conferido: 0.6 move. */
        const val PAN_STEP = 0.6

        /** Passo de tilt. 0.5 funciona nos dois sentidos; 1.0 so para cima. */
        const val TILT_STEP = 0.5
    }
}
