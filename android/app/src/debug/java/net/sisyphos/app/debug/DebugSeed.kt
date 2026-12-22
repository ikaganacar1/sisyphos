package net.sisyphos.app.debug

import android.content.Intent
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import net.sisyphos.app.AppContainer
import net.sisyphos.app.data.db.ConversationEntity
import net.sisyphos.app.data.db.JournalEntity
import net.sisyphos.app.data.db.LocalStatus
import net.sisyphos.app.data.db.MessageEntity
import net.sisyphos.app.data.db.RunEntity
import net.sisyphos.app.data.encodeHealth
import net.sisyphos.app.data.encodeSources
import net.sisyphos.app.net.api.AlertDto
import net.sisyphos.app.net.api.CardLoad
import net.sisyphos.app.net.api.EndpointKind
import net.sisyphos.app.net.api.FindingDto
import net.sisyphos.app.net.api.GpuDto
import net.sisyphos.app.net.api.HealthDto
import net.sisyphos.app.net.api.LoadHistory
import net.sisyphos.app.net.api.ModelCapabilities
import net.sisyphos.app.net.api.ModelDto
import net.sisyphos.app.net.api.ModelLoading
import net.sisyphos.app.net.api.ModelsResponse
import net.sisyphos.app.net.api.MonitorSnapshot
import net.sisyphos.app.net.api.RepairDto
import net.sisyphos.app.net.api.RepairResponse
import net.sisyphos.app.net.api.RunningModel
import net.sisyphos.app.net.api.SourceDto
import net.sisyphos.app.net.api.UnseenDto
import net.sisyphos.app.net.events.ConnectionState

/**
 * Debug builds only: `adb shell am start -n net.sisyphos.app/.MainActivity --ei seed 1 [--es open seed-c1]` fills
 * Room with generic sample conversations and skips the pairing screen, so the chat screens can be looked at on
 * an emulator that cannot pair. The release source set has a no-op object of the same name.
 */
object DebugSeed {
    /** Sample data instead of a server, for the whole process: the screens then never ask the network. */
    @Volatile
    var active: Boolean = false
        private set

    private val connected = MutableStateFlow<ConnectionState>(ConnectionState.Connected(EndpointKind.LAN))
    val connection: StateFlow<ConnectionState>? get() = connected.takeIf { active }

    fun requested(intent: Intent?): Boolean = (intent?.extras?.get("seed")?.toString() == "1").also {
        if (it) active = true
        troubled = intent?.getStringExtra("more") == "1"
        hour = intent?.getIntExtra("hour", -1)?.takeIf { value -> value in 0..23 }
        if (it && intent?.getStringExtra("link") == "off") {
            connected.value = ConnectionState.Offline(System.currentTimeMillis() - 540_000)
        }
    }

    /** The hour whose light the hill is drawn in (`--ei hour 6`); null: the clock's. */
    @Volatile
    var hour: Int? = null
        private set

    /** `--es more 1`: two open alerts and a tool that waits for the owner's word. */
    private var troubled = false

    private var step = 0

    /** Two cards at work, a little different at every call, so that the drawing of the load can be watched. */
    fun monitor(): MonitorSnapshot? {
        if (!active) return null
        step++
        fun wave(phase: Double, low: Double, high: Double, at: Int = step) =
            low + (high - low) * (0.5 + 0.5 * sin(at * 0.55 + phase) * cos(at * 0.21 + phase * 2))
        fun past(phase: Double, low: Double, high: Double) = (step - 35..step).map { wave(phase, low, high, it).roundToInt().toDouble() }
        return MonitorSnapshot(
            gpus = listOf(
                GpuDto(0, "NVIDIA GeForce RTX 3090", wave(0.4, 58.0, 71.0).roundToInt().toDouble(), 21_840.0, 24_576.0,
                    wave(0.0, 34.0, 97.0).roundToInt().toDouble(), wave(0.2, 180.0, 312.0).roundToInt().toDouble()),
                GpuDto(1, "NVIDIA GeForce RTX 3090", wave(1.3, 49.0, 63.0).roundToInt().toDouble(), 20_310.0, 24_576.0,
                    wave(1.7, 18.0, 82.0).roundToInt().toDouble(), wave(1.1, 120.0, 268.0).roundToInt().toDouble()),
            ),
            running = listOf(RunningModel("muse-fast", "ready")),
            gatewayInflight = 1,
            routerOnline = true,
            diskFreeBytes = 795_000_000_000,
            sampledAt = Instant.now().toString(),
            load = LoadHistory(10.0, listOf(CardLoad(0, past(0.0, 34.0, 97.0)), CardLoad(1, past(1.7, 18.0, 82.0)))),
        )
    }

    private val report = HealthDto(
        at = "2026-12-22 21:04:00",
        findings = listOf(
            FindingDto("f1", "warning", "Wi-Fi kartı kapalı, ama sistem bağlı sanıyor", "wlp8s0 arayüzü kapalı, NetworkManager 'bağlı' diyor.",
                "Bağlantıyı kapatıp aç; düzelmezse sunucuyu yeniden başlat."),
            FindingDto("f2", "warning", "plasmashell sürekli işlemci kullanıyor", "Şu an 1 çekirdek, 18 gündür ortalama 0,5.",
                "Programı kapatıp yeniden aç; masaüstünün parçasıysa oturumu kapatıp aç."),
            FindingDto("f4", "warning", "Yedek alınamadı", "Yedek diski bağlı değil. Son sağlam yedek 2 gün önce.",
                "Yedek diskinin bağlı olduğuna bak, sonra yeniden dene.",
                RepairDto("Şimdi yedek al", "Yeni bir yedek alınır; eskilerden hangilerinin kalacağı her geceki gibi belirlenir.")),
            FindingDto("f3", "info", "Yeniden başlatma bekliyor", "2026-12-09 tarihinden beri.", "Uygun bir zamanda yeniden başlat."),
        ),
        unknown = listOf(UnseenDto("disk sağlığı", "süre yetmedi")),
        checks = listOf("ağ", "günlük (ath12k)"),
    )

    /** The doctor's report of the sample server, after the time a real one takes. */
    suspend fun health(): HealthDto? = if (!active) null else {
        delay(1_600)
        report.copy(checks = emptyList())
    }

    /** The sample repair works: the finding is gone afterwards. */
    suspend fun repair(finding: String): RepairResponse? = if (!active) null else {
        delay(2_500)
        RepairResponse("fixed", report.copy(checks = emptyList(), findings = report.findings.filterNot { it.id == finding }))
    }

    fun openId(intent: Intent?): String? = intent?.getStringExtra("open")

    suspend fun seed(container: AppContainer) = withContext(Dispatchers.IO) {
        container.modelsState.replaceAll(
            ModelsResponse(
                items = listOf(
                    ModelDto("muse-fast", "llama.cpp", ModelCapabilities(vision = false), true, "ready"),
                    ModelDto(
                        "qwen3.8-27b", "llama.cpp", ModelCapabilities(vision = true), true, "loading",
                        loading = ModelLoading("KV belleği ayrılıyor", 42.0),
                    ),
                    ModelDto("Qwen3.6-35B-A3B", "vllm", ModelCapabilities(), false, "unloaded"),
                ),
                defaultText = "muse-fast",
            ),
        )
        val db = container.db
        val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        fun at(minutesAgo: Long) = now.minus(minutesAgo, ChronoUnit.MINUTES).toString()
        db.clearAllTables()
        db.conversations().upsertAll(
            listOf(
                ConversationEntity("seed-c1", "RTX 3090 güç limiti", "muse-fast", at(60), at(0)),
                ConversationEntity("seed-c2", "vLLM'de 128k bağlam", "muse-fast", at(30), at(4)),
                ConversationEntity("seed-c9", "Wi-Fi neden çalışmıyor?", "muse-fast", at(24), at(7)),
                ConversationEntity("seed-c3", "SearXNG ayarları", "muse-fast", at(25), at(8)),
                ConversationEntity("seed-c4", "Fatura fotoğrafı", "qwen3.8-27b", at(20), at(9)),
                ConversationEntity("seed-c5", "Fotoğraf yorumu", "qwen3.8-27b", at(15), at(10)),
                ConversationEntity("seed-c6", "systemd yeniden başlatma döngüsü", "Qwen3.6-35B-A3B", at(2000),
                    at(1500)),
                ConversationEntity("seed-c7", "Kapadokya hafta sonu", "Qwen3.6-35B-A3B", at(5000), at(4300)),
                ConversationEntity("seed-c8", "asyncio zaman aşımı", "muse-fast", at(20000), at(14400)),
            ),
        )
        val sources = listOf(
            SourceDto(1, "Parallelism and Scaling", "https://docs.example.org/parallelism", "docs.example.org",
                "2026-11-14", "full"),
            SourceDto(2, "Quantized KV Cache", "https://docs.example.org/kv-cache", "docs.example.org", "2026-10-02",
                "full"),
            SourceDto(3, "2x3090 ile 128k bağlam denemesi", "https://forum.example.net/t/128k", "forum.example.net",
                "2026-12-09", "snippet"),
            SourceDto(4, "Bellek kullanımı ipuçları", "https://blog.example.com/memory", "blog.example.com", null,
                "full"),
        )
        val answer = "## 128k bağlam için üç ayar\n\n" +
            "Modeli iki karta bölüp bağlam sınırını açıkça verin [1]; KV önbelleği fp8 olsun [2].\n\n" +
            "- `--tensor-parallel-size 2` iki karta böler\n- `--max-model-len 131072` bağlam sınırı\n" +
            "- `--kv-cache-dtype fp8` KV'yi küçültür [2]\n\n" +
            "```bash\nserve model \\\n  --tensor-parallel-size 2 \\\n  --max-model-len 131072\n```\n\n" +
            "Yüklemede `--gpu-memory-utilization` 0.92'yi geçmesin [3]."
        db.messages().upsertAll(
            listOf(
                msg("u1", "seed-c1", "user", "İki 3090'da 128k bağlamı nasıl çalıştırırım?", "done", at(1)),
                msg(
                    "a1", "seed-c1", "assistant",
                    answer.substringBefore("Yüklemede") +
                        "Yüklemede `--gpu-memory-utilization` 0.92'yi geçmesin; CUDA grafikleri için pay",
                    "pending", at(0), runId = "seed-r1", sources = encodeSources(sources),
                ),
                msg("u2", "seed-c2", "user", "İki 3090'da 128k bağlamı nasıl çalıştırırım?", "done", at(6)),
                msg("a2", "seed-c2", "assistant", answer, "done", at(5), sources = encodeSources(sources),
                    finish = "length"),
                msg("u10", "seed-c9", "user", "Wi-Fi neden çalışmıyor?", "done", at(8)).copy(server = true),
                msg("a10", "seed-c9", "assistant",
                    "Wi-Fi kartı kapalı; NetworkManager'ın \"bağlı\" demesi eski bilgi.\n\n**Kanıt:** `ath12k_pci` sürücüsü bu açılışta 73 " +
                        "hata verdi, 20'si `IO_PAGE_FAULT`. İnternet şu an kablodan geliyor.\n\n**Yapılabilecek:** Bağlantıyı kapatıp açın:\n\n" +
                        "```bash\nnmcli radio wifi off\nnmcli radio wifi on\n```\n\nDüzelmezse bekleyen yeniden başlatmayı yapın.",
                    "done", at(7)).copy(healthJson = encodeHealth(report)),
                msg("u11", "seed-c9", "user", "Diskim dolmak üzere mi?", "done", at(6)).copy(server = true),
                msg("a11", "seed-c9", "assistant", "Bilmiyorum; şu an sunucuya bakamadım.", "done", at(5))
                    .copy(healthJson = encodeHealth(HealthDto(error = "Doktor servisi çalışmıyor."))),
                msg("u3", "seed-c3", "user", "Hangi motorları kapatmalıyım?", "done", at(10)),
                msg(
                    "a3", "seed-c3", "assistant",
                    "Sık hata veren ve yavaş dönen motorları kapatmak en hızlı kazanç olur:\n\n" +
                        "- `qwant` art arda 429 döndürüyor\n- `startpage` sık sık zaman aşımına düşüyor",
                    "error", at(9), runId = "seed-r3", errorCode = "upstream_restarted",
                    errorMessage = "Sunucu yeniden başladı. Yazılan kısım saklandı.",
                ),
                msg("u5", "seed-c4", "user", "Fotoğraftaki toplam ne kadar?", "done", at(11),
                    attachments = "[\"up1\"]"),
                msg("a5", "seed-c4", "assistant", "", "pending", at(9), runId = "seed-r5"),
                msg("u6", "seed-c5", "user", "Bu fotoğrafta ne var?", "sending", at(10),
                    local = LocalStatus.SEND_FAILED),
                msg("u7", "seed-c6", "user", "Servis neden sürekli yeniden başlıyor?", "done", at(1501)),
                msg("a7", "seed-c6", "assistant", "StartLimitIntervalSec=0 birimi pes ettirmez; önce günlüğe bak.",
                    "done", at(1500)),
                msg("u8", "seed-c7", "user", "Cumartesi için plan?", "done", at(4301)),
                msg("a8", "seed-c7", "assistant", "Cumartesi sabah Göreme'de balon, öğleden sonra Ihlara Vadisi.",
                    "done", at(4300)),
                msg("u9", "seed-c8", "user", "asyncio zaman aşımı nasıl verilir?", "done", at(14401)),
                msg("a9", "seed-c8", "assistant", "asyncio.timeout(10) bağlam yöneticisi wait_for'dan daha temiz.",
                    "done", at(14400)),
            ),
        )
        container.alertsState.replaceAll(
            if (!troubled) emptyList() else listOf(
                AlertDto("al1", "critical", "Sisyphos'a ulaşılamıyor", "llama-swap yanıt vermiyor. 60 saniyedir sürüyor.", openedAt = at(3)),
                AlertDto("al2", "warning", "GPU0 çok sıcak", "GPU0 87 °C.", openedAt = at(6)),
            ),
        )
        if (troubled) {
            val ms = System.currentTimeMillis()
            db.journal().insertIgnore(
                JournalEntity(
                    "seed-p1", "seed-r5", "seed-c4", "a5", "device.status", "{}", "low", "Pilin durumuna göre cevap vermek için bakmam gerekiyor.",
                    forcedAsk = true, decision = "ask", state = "received", receivedAt = ms, deadlineAt = ms + 600_000, updatedAt = ms,
                ),
            )
        }
        db.runs().upsert(RunEntity("seed-r1", "seed-c1", "a1", "generating", "", "running"))
        db.runs().upsert(RunEntity("seed-r5", "seed-c4", "a5", "loading_model", "Model yükleniyor.", "running"))
    }

    private fun msg(
        id: String,
        conversation: String,
        role: String,
        text: String,
        status: String,
        createdAt: String,
        runId: String? = null,
        sources: String = "[]",
        finish: String? = null,
        errorCode: String? = null,
        errorMessage: String? = null,
        local: String? = null,
        attachments: String = "[]",
    ) = MessageEntity(
        id = id,
        conversationId = conversation,
        role = role,
        text = text,
        status = local ?: status,
        model = null,
        sourcesJson = sources,
        attachmentsJson = attachments,
        errorCode = errorCode,
        errorMessage = errorMessage,
        runId = runId,
        createdAt = createdAt,
        clientMsgId = if (local != null) id else null,
        finishReason = finish,
    )
}
