package br.com.fortalezadigitalsecurity.licencas

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Aviso de pedido de liberacao novo, mesmo com a Central fechada.
 *
 * Usa o agendador do proprio Android (JobScheduler): de 15 em 15 minutos,
 * com internet, pergunta ao servidor quantos pedidos estao esperando e
 * mostra uma notificacao quando chega um novo. Nao usa biblioteca externa
 * (a versao 3.0.0 usava o WorkManager, que fechava o app ao abrir).
 */
class AvisosJob : JobService() {

    companion object {
        const val PREFS = "central_avisos"
        const val SERVIDOR = "servidor"
        const val SENHA = "senha"
        const val LIGADO = "ligado"
        const val ULTIMO_AVISADO = "ultimo_avisado"
        private const val ID_TAREFA = 4711
        private const val CANAL = "pedidos"
        // Canal novo (o antigo "pedidos" e apagado): som, vibracao e pop-up declarados.
        const val CANAL_ALERTA = "pedidos_alerta"
        private const val DIAG_EM = "diag_em"
        private const val DIAG_TEXTO = "diag_texto"

        /** Liga ou desliga a conferencia de 15 em 15 minutos. Nunca derruba o app. */
        fun configurar(contexto: Context, servidor: String, senha: String, ligado: Boolean) {
            try {
                contexto.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(SERVIDOR, servidor)
                    .putString(SENHA, senha)
                    .putBoolean(LIGADO, ligado)
                    .apply()
                val agenda = contexto.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
                if (ligado && servidor.isNotEmpty() && senha.isNotEmpty()) {
                    // Principal: o monitor em primeiro plano (confere a cada ~45 s).
                    MonitorService.ligar(contexto)
                    // Reserva: o agendador de 15 em 15 min, caso o sistema encerre o monitor.
                    val tarefa = JobInfo.Builder(ID_TAREFA, ComponentName(contexto, AvisosJob::class.java))
                        .setPeriodic(15 * 60 * 1000L)
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                        .setPersisted(true)
                        .build()
                    agenda.schedule(tarefa)
                } else {
                    MonitorService.desligar(contexto)
                    agenda.cancel(ID_TAREFA)
                }
            } catch (erro: Exception) {
                // Sem agendador neste celular: a Central segue funcionando sem aviso.
            }
        }

        /** Pergunta ao servidor e avisa se chegou pedido novo. */
        fun conferir(contexto: Context) {
            try {
                conferirInterno(contexto)
            } catch (erro: Exception) {
                registrar(contexto, "Falha ao falar com o servidor (" + erro.javaClass.simpleName + "). Sem internet?")
                throw erro
            }
        }

        private fun conferirInterno(contexto: Context) {
            val prefs = contexto.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!prefs.getBoolean(LIGADO, false)) {
                registrar(contexto, "Aviso desligado nesta Central.")
                return
            }
            val servidor = (prefs.getString(SERVIDOR, "") ?: "").trimEnd('/')
            val senha = prefs.getString(SENHA, "") ?: ""
            if (servidor.isEmpty() || senha.isEmpty()) return
            val conexao = URL("$servidor/admin/resumo").openConnection() as HttpURLConnection
            try {
                conexao.connectTimeout = 15000
                conexao.readTimeout = 20000
                conexao.setRequestProperty("Authorization", "Bearer $senha")
                val codigoHttp = conexao.responseCode
                if (codigoHttp != 200) {
                    registrar(
                        contexto,
                        "O servidor respondeu " + codigoHttp +
                            (if (codigoHttp == 401 || codigoHttp == 403) " (senha recusada ou endereco bloqueado)." else ".")
                    )
                    return
                }
                val texto = conexao.inputStream.bufferedReader().use { it.readText() }
                val resumo = JSONObject(texto)
                val pendentes = resumo.optInt("pedidos_pendentes", 0)
                val ultimo = if (resumo.isNull("ultimo_pedido_em")) "" else resumo.optString("ultimo_pedido_em", "")
                val avisado = prefs.getString(ULTIMO_AVISADO, "") ?: ""
                registrar(
                    contexto,
                    "Conferiu: " + pendentes + " pedido(s) pendente(s). Ultimo pedido: " +
                        (if (ultimo.isEmpty()) "-" else ultimo) + ". Ultimo avisado: " +
                        (if (avisado.isEmpty()) "-" else avisado) + "."
                )
                if (pendentes > 0 && ultimo.isNotEmpty() && ultimo > avisado) {
                    val primeiro = resumo.optJSONArray("pedidos_recentes")?.optJSONObject(0)
                    val titulo = if (pendentes == 1) "Pedido de liberação" else "$pendentes pedidos de liberação"
                    val corpo = if (primeiro != null) {
                        "${primeiro.optString("nome")} — ${primeiro.optString("app_nome")} (código ${primeiro.optString("codigo")})"
                    } else {
                        "Abra a Central para liberar."
                    }
                    notificar(contexto, titulo, corpo)
                    prefs.edit().putString(ULTIMO_AVISADO, ultimo).apply()
                    registrar(contexto, "AVISOU agora: " + titulo + ". " + (situacaoNotificacao(contexto) ?: "Notificacao liberada."))
                }
            } finally {
                conexao.disconnect()
            }
        }

        /** Mostra uma notificacao de teste, para o dono confirmar que chega. */
        fun testar(contexto: Context): Boolean {
            if (Build.VERSION.SDK_INT >= 33 &&
                contexto.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }
            notificar(contexto, "Aviso de teste", "Funcionou! É assim que você vai ser avisado quando chegar um pedido de liberação.")
            return true
        }

        /** Cria (se ainda nao existir) o canal do aviso de pedido: som, vibracao e pop-up. */
        fun garantirCanal(contexto: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            try {
                val gerente = contexto.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val canal = NotificationChannel(
                    CANAL_ALERTA, "Pedidos de liberação (alerta)", NotificationManager.IMPORTANCE_HIGH
                )
                canal.description = "Avisa na hora, com pop-up e som, quando chega um pedido de liberação."
                canal.enableVibration(true)
                canal.vibrationPattern = longArrayOf(0, 300, 200, 300)
                canal.enableLights(true)
                canal.setShowBadge(true)
                canal.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                canal.setSound(
                    android.provider.Settings.System.DEFAULT_NOTIFICATION_URI,
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                gerente.createNotificationChannel(canal)
                // O canal antigo pode ter sido silenciado ou bloqueado: sai de cena.
                gerente.deleteNotificationChannel(CANAL)
            } catch (erro: Exception) {
                // Sem canal novo, o Android usa o padrao; a Central segue funcionando.
            }
        }

        /** null = notificacao liberada; senao, o motivo de estar bloqueada. */
        fun situacaoNotificacao(contexto: Context): String? {
            if (Build.VERSION.SDK_INT >= 33 &&
                contexto.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return "BLOQUEADA: a permissao de notificacao nao foi dada ao app."
            }
            val gerente = contexto.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (!gerente.areNotificationsEnabled()) {
                return "BLOQUEADA: as notificacoes do app estao desligadas nas configuracoes do celular."
            }
            if (Build.VERSION.SDK_INT >= 26) {
                val canal = gerente.getNotificationChannel(CANAL_ALERTA)
                if (canal != null && canal.importance == NotificationManager.IMPORTANCE_NONE) {
                    return "BLOQUEADA: o canal \"Pedidos de liberacao\" esta desligado."
                }
                if (canal != null && canal.importance < NotificationManager.IMPORTANCE_HIGH) {
                    return "Liberada, mas SEM pop-up: a importancia do canal esta baixa nas configuracoes."
                }
            }
            return null
        }

        private fun registrar(contexto: Context, texto: String) {
            try {
                contexto.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putLong(DIAG_EM, System.currentTimeMillis())
                    .putString(DIAG_TEXTO, texto)
                    .apply()
            } catch (erro: Exception) {
            }
        }

        /** Texto simples com o estado do vigia, para o dono ler na tela. */
        fun diagnostico(contexto: Context): String {
            val prefs = contexto.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val linhas = ArrayList<String>()
            linhas.add("Vigia: " + (if (prefs.getBoolean(LIGADO, false)) "ligado" else "DESLIGADO"))
            linhas.add("Notificacao: " + (situacaoNotificacao(contexto) ?: "liberada, com pop-up."))
            try {
                val pm = contexto.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                linhas.add(
                    "Bateria: " + (if (pm.isIgnoringBatteryOptimizations(contexto.packageName))
                        "sem economia (bom)" else "COM economia (o Android pode segurar o vigia)")
                )
            } catch (erro: Exception) {
            }
            val quando = prefs.getLong(DIAG_EM, 0L)
            if (quando == 0L) {
                linhas.add("Ultima conferencia: ainda nao houve. Espere cerca de 1 minuto e abra de novo.")
            } else {
                val segundos = (System.currentTimeMillis() - quando) / 1000L
                val hora = java.text.SimpleDateFormat("dd/MM HH:mm:ss", java.util.Locale("pt", "BR"))
                    .format(java.util.Date(quando))
                linhas.add("Ultima conferencia: " + hora + " (ha " + segundos + " s).")
                linhas.add(prefs.getString(DIAG_TEXTO, "") ?: "")
                if (segundos > 180) linhas.add("ATENCAO: faz mais de 3 minutos sem conferir. O vigia pode ter sido encerrado.")
            }
            return linhas.joinToString("\n")
        }

        private fun notificar(contexto: Context, titulo: String, corpo: String) {
            if (Build.VERSION.SDK_INT >= 33 &&
                contexto.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return
            val gerente = contexto.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val abrir = contexto.packageManager.getLaunchIntentForPackage(contexto.packageName) ?: return
            val toque = PendingIntent.getActivity(
                contexto, 0, abrir, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val construtor = if (Build.VERSION.SDK_INT >= 26) {
                garantirCanal(contexto)
                Notification.Builder(contexto, CANAL_ALERTA)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(contexto)
            }
            val aviso = construtor
                .setSmallIcon(R.drawable.ic_aviso)
                .setContentTitle(titulo)
                .setContentText(corpo)
                .setStyle(Notification.BigTextStyle().bigText(corpo))
                .setAutoCancel(true)
                .setContentIntent(toque)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setPriority(Notification.PRIORITY_HIGH)
                .setDefaults(Notification.DEFAULT_ALL)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .build()
            // Um numero para cada aviso: dois pedidos seguidos nao se atropelam.
            gerente.notify((System.currentTimeMillis() / 1000L % 1000000L).toInt() + 100, aviso)
        }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        Thread {
            try {
                conferir(applicationContext)
                // O monitor morreu? O agendador de reserva tenta levantar de novo.
                val prefs = applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                if (prefs.getBoolean(LIGADO, false) && (prefs.getString(SENHA, "") ?: "").isNotEmpty()) {
                    MonitorService.ligar(applicationContext)
                }
            } catch (erro: Exception) {
                // Sem internet ou servidor fora: tenta de novo na proxima rodada.
            }
            jobFinished(params, false)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = true
}
