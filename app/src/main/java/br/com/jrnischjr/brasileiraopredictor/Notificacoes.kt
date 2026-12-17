package br.com.jrnischjr.brasileiraopredictor

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.app.PendingIntent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.*
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

class LembreteJogoWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        if (Build.VERSION.SDK_INT >= 33 && applicationContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return Result.success()
        val casa = inputData.getString("casa") ?: "Mandante"
        val fora = inputData.getString("fora") ?: "Visitante"
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = "lembretes_jogos"
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(NotificationChannel(channel, "Lembretes de jogos", NotificationManager.IMPORTANCE_DEFAULT))
        val abrirApp = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("origem_notificacao", true)
            putExtra("time_mandante", casa)
            putExtra("time_visitante", fora)
        }
        val cliqueNotificacao = PendingIntent.getActivity(
            applicationContext,
            inputData.getString("chave")?.hashCode() ?: casa.hashCode(),
            abrirApp,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(applicationContext, channel)
            .setSmallIcon(applicationContext.applicationInfo.icon)
            .setContentIntent(cliqueNotificacao)
            .setContentTitle("Falta pouco para o jogo!")
            .setContentText("$casa x $fora começa em aproximadamente 30 minutos.")
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(applicationContext).notify(inputData.getString("chave")?.hashCode() ?: casa.hashCode(), n)
        return Result.success()
    }
}

// Fase 4: notificações de marco (palpites da rodada prontos; rodada
// encerrada com os pontos do usuário). Disciplina herdada do Solicita:
// marco só dispara com evidência completa dos dados carregados — leitura
// parcial ou ausência nunca gera marco — e nunca duas vezes o mesmo
// marco (dedup persistido por temporada+rodada+marco). Sem jogos da
// edição importados, nada dispara; o mecanismo fica pronto e testável
// com os dados existentes, sem inventar evento. Os lembretes de jogo
// acima continuam exatamente como estavam.
object NotificacoesMarco {
    private const val CANAL = "marcos_rodada"
    private const val PREFS = "predictor_prefs"
    private const val CHAVE_ATIVO = "marcos_ativos"
    private const val CHAVE_NOTIFICADOS = "marcos_notificados"

    fun ativo(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(CHAVE_ATIVO, true)

    fun definirAtivo(context: Context, ativo: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(CHAVE_ATIVO, ativo).apply()
    }

    private fun chaveMarco(temporada: Int, rodada: Int, marco: String) =
        "$temporada:$rodada:$marco"

    private fun jaNotificado(context: Context, chave: String): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(CHAVE_NOTIFICADOS, emptySet())
            ?.contains(chave) == true

    private fun registrar(context: Context, chave: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val atuais = prefs.getStringSet(CHAVE_NOTIFICADOS, emptySet())
            ?.toMutableSet() ?: mutableSetOf()
        atuais.add(chave)
        prefs.edit().putStringSet(CHAVE_NOTIFICADOS, atuais).apply()
    }

    private fun permissaoConcedida(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    // Retorna true somente se a notificação foi realmente entregue.
    // Desligado nas Configurações, sem permissão ou já notificado:
    // retorna false SEM registrar dedup — se o usuário religar ou
    // conceder a permissão depois, o marco ainda pode avisar uma vez.
    private fun notificar(
        context: Context,
        temporada: Int,
        rodada: Int,
        marco: String,
        titulo: String,
        texto: String
    ): Boolean {
        if (!ativo(context)) return false
        val chave = chaveMarco(temporada, rodada, marco)
        if (jaNotificado(context, chave)) return false
        if (!permissaoConcedida(context)) return false
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CANAL, "Marcos da rodada", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val abrirApp = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("origem_notificacao", true)
            putExtra("marco_rodada", rodada)
        }
        val clique = PendingIntent.getActivity(
            context,
            chave.hashCode(),
            abrirApp,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notificacao = NotificationCompat.Builder(context, CANAL)
            .setSmallIcon(context.applicationInfo.icon)
            .setContentIntent(clique)
            .setContentTitle(titulo)
            .setContentText(texto)
            .setStyle(NotificationCompat.BigTextStyle().bigText(texto))
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(context).notify(chave.hashCode(), notificacao)
        registrar(context, chave)
        return true
    }

    fun palpitesProntos(context: Context, temporada: Int, rodada: Int): Boolean =
        notificar(
            context, temporada, rodada, "palpites_prontos",
            "🎯 Palpites da rodada $rodada prontos!",
            "O Profeta já analisou os jogos da rodada $rodada. " +
                "Abra a aba Palpites e faça os seus antes do apito."
        )

    // Pontos pela regra oficial do ranking (scripts/atualizar_ranking.py):
    // placar exato vale 3, acertar o resultado (1X2) vale 1, usando o
    // placar digitado pelo próprio torcedor.
    fun rodadaEncerrada(
        context: Context,
        temporada: Int,
        rodada: Int,
        pontos: Int,
        avaliados: Int
    ): Boolean =
        notificar(
            context, temporada, rodada, "rodada_encerrada",
            "🏁 Rodada $rodada encerrada!",
            if (avaliados > 0)
                "Você fez $pontos ${if (pontos == 1) "ponto" else "pontos"} " +
                    "na rodada $rodada. Confira como ficou o ranking."
            else
                "Todos os jogos da rodada $rodada terminaram. " +
                    "Confira como ficou a tabela."
        )
}

object AgendadorNotificacoes {
    fun agendar(context: Context, chave: String, casa: String, fora: String, dataUtc: String) {
        try {
            val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC"); isLenient = false }
            val inicio = f.parse(dataUtc.take(19))?.time ?: return
            val atraso = inicio - TimeUnit.MINUTES.toMillis(30) - System.currentTimeMillis()
            if (atraso <= 0) return
            val dados = workDataOf("casa" to casa, "fora" to fora, "chave" to chave)
            val pedido = OneTimeWorkRequestBuilder<LembreteJogoWorker>().setInputData(dados).setInitialDelay(atraso, TimeUnit.MILLISECONDS).build()
            WorkManager.getInstance(context).enqueueUniqueWork("lembrete_${chave.hashCode()}", ExistingWorkPolicy.REPLACE, pedido)
        } catch (erro: Exception) { Log.e("AgendadorNotificacoes", "Falha ao agendar lembrete para $casa x $fora", erro) }
    }
}
