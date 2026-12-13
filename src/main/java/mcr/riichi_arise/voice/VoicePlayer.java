package mcr.riichi_arise.voice;

import java.io.BufferedInputStream;
import java.io.InputStream;
import java.util.ArrayDeque;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.SourceDataLine;

import com.mojang.logging.LogUtils;

import javazoom.jl.decoder.Bitstream;
import javazoom.jl.decoder.Decoder;
import javazoom.jl.decoder.Header;
import javazoom.jl.decoder.SampleBuffer;

import mcr.riichi_arise.RichiConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;

/**
 * 内置 mp3 播放器（客户端）。
 * <p>
 * 用 jlayer（mp3 解码库，随 mod 打包）直接解码 mp3 → PCM，写入常驻的 javax.sound SourceDataLine 播放。
 * 绕开 MC 原生 SoundEngine 仅支持 .ogg 的限制，也规避 javax.sound.sampled 在 mod 类加载器下
 * SPI 未必被发现的隐患。
 * </p>
 * <p>
 * 与"每次播放新开线程 + 新开音频行"的做法不同，本播放器消除首次播放的明显延迟：
 * <ol>
 * <li>{@link #warmup()} 在客户端启动时于后台线程预先触碰音频子系统（SPI/混音器枚举）、打开常驻音频行、
 * 并解码一段内置语音以预热 jlayer 解码类；</li>
 * <li>播放线程常驻（daemon），音频行跨次复用，播放时只需解码 + 写数据。</li>
 * </ol>
 * 新语音事件会打断当前播放（generation 递增，播放循环在帧边界立即退出）；队列只保留最新一条，避免积压补播。
 * </p>
 */
public final class VoicePlayer {
	private VoicePlayer() {
	}

	/** 待播队列（最多保留最新一条） */
	private static final ArrayDeque<Job> PENDING = new ArrayDeque<>();
	/** 常驻播放线程 */
	private static volatile Thread worker;
	/** 播放代次：每次 play()/stopAll() 递增，播放循环据此判断自己是否已被取代 */
	private static volatile long generation;
	/** 常驻音频行与格式（复用，避免每次播放重新初始化音频设备） */
	private static SourceDataLine line;
	private static AudioFormat lineFormat;
	/** 主播放线程是否正在播一条语音（isBusy 判定用） */
	private static volatile boolean playing;
	/** 并行播放中的语音条数（多家和牌语音同时播） */
	private static final java.util.concurrent.atomic.AtomicInteger CONCURRENT =
			new java.util.concurrent.atomic.AtomicInteger();
	/** 报番代次：清掉报番语音时递增，只中止报番类任务（不影响正在播的荣/自摸等 act 语音） */
	private static volatile long fanToken;

	/** 一次播放请求：音频流 + 其代次 + 是否报番类 + 报番代次 + 音源世界坐标 + 开始播放回调 + 播完回调（回调均可为 null） */
	private record Job(InputStream in, long gen, boolean fan, long fanToken, Vec3 source, Runnable onStart, Runnable onDone) {
	}

	/** 世界播报可听半径（与 MC 音源线性衰减一致：超出即不播） */
	private static final double SOUND_RANGE = 16.0;

	/** 播报某角色某事件的语音；资源包未提供该音频时写日志并跳过 */
	public static void play(String charId, VoiceEvents ev) {
		play(charId, ev, null, null);
	}

	/** 同上；语音自然播完后回调 onDone（播放线程调用） */
	public static void play(String charId, VoiceEvents ev, Runnable onDone) {
		play(charId, ev, null, onDone);
	}

	/** 同上；source 为音源世界坐标（null = 不做距离衰减），语音自然播完后回调 onDone */
	public static void play(String charId, VoiceEvents ev, Vec3 source, Runnable onDone) {
		if (charId == null || charId.isEmpty())
			return;
		// 世界播报：超出可听半径或游戏声音静音直接不播（与 MC 普通音效一致，也省去开流/解码）
		if (worldGain(source) * mcVolume() <= 0.01)
			return;
		InputStream in = VoiceCache.open(charId, ev);
		if (in == null && ev == VoiceEvents.DRICH) {
			// 资源包未提供两立直宣言：回退普通立直语音
			ev = VoiceEvents.RICH;
			in = VoiceCache.open(charId, ev);
		}
		if (in == null) {
			// 听牌/未听、两立直宣言属于可选语音（多数角色没有），缺失时不打扰日志
			if (!isOptional(ev))
				LogUtils.getLogger().warn("[voice] 无可用语音文件: {} {}（资源包未提供该音频）",
						charId, ev.act());
			return;
		}
		long gen = ++generation; // 先递增：当前播放中的语音随即失效
		int dropped;
		synchronized (PENDING) {
			dropped = drainPendingLocked(); // 丢弃未播的积压
			PENDING.add(new Job(in, gen, false, 0, source, null, onDone));
			PENDING.notifyAll();
		}
		warnDropped("新的 " + ev.act() + " 语音", dropped);
		startWorker();
	}

	/** 可选语音（缺失静默跳过、不写日志）：流局听牌/未听与两立直宣言 */
	private static boolean isOptional(VoiceEvents ev) {
		return ev == VoiceEvents.TENPAI || ev == VoiceEvents.NOTEN || ev == VoiceEvents.DRICH;
	}

	/**
	 * 报番语音：追加到播放队列尾部（不丢积压、不打断当前播报），按入队顺序接续播放。
	 * 音频缺失时静默跳过。随后的 {@link #play} 会递增代次并清空积压，即新 act 语音/清场会打断报番。
	 */
	public static void enqueue(String charId, String fanKey) {
		enqueue(charId, fanKey, null, null);
	}

	/** 同上；source 为音源世界坐标（null = 不做距离衰减），该条语音自然播完后回调 onDone（播放线程调用） */
	public static void enqueue(String charId, String fanKey, Vec3 source, Runnable onDone) {
		enqueueOrSkip(charId, fanKey, source, null, onDone);
	}

	/** 入队一条报番语音；音频缺失时返回 false（由调用方决定如何补齐进度） */
	public static boolean enqueueOrSkip(String charId, String fanKey, Runnable onDone) {
		return enqueueOrSkip(charId, fanKey, null, null, onDone);
	}

	/**
	 * 入队一条报番语音：onStart 在该条真正开始播放时回调（用于让界面文字与语音同时出现），
	 * onDone 在自然播完后回调；只有**音频文件缺失**才返回 false（由调用方决定如何补齐进度）。
	 * <p>
	 * 不在入队时做距离/音量门限：报番是「界面播报」，结算界面（默认 FLOAT 悬浮牌桌上空）不接管输入，
	 * 玩家/观战者在报番进行中走动就会让后续条目（排在最后的宝牌）被逐条判成"不可听"而丢弃，
	 * 表现为不稳定的漏念，且漏几条取决于走动时机；同时界面 extras 会一次跳好几条。
	 * 是否可听交给播放时的逐帧增益（{@link #toBytes}/{@link #decodeAndWrite}），条目本身始终入队。
	 * </p>
	 */
	public static boolean enqueueOrSkip(String charId, String fanKey, Vec3 source, Runnable onStart, Runnable onDone) {
		if (charId == null || charId.isEmpty() || fanKey == null || fanKey.isEmpty())
			return false;
		InputStream in = VoiceCache.openFan(charId, fanKey);
		if (in == null)
			return false;
		synchronized (PENDING) {
			PENDING.add(new Job(in, generation, true, fanToken, source, onStart, onDone));
			PENDING.notifyAll();
		}
		startWorker();
		return true;
	}

	/**
	 * 清掉报番类语音：丢弃排队中的报番任务，并让正在播的那一条报番立即中止；
	 * 正在播的荣/自摸等 act 语音不受影响（播放循环只对报番任务校验 {@link #fanToken}）。
	 * 用于新一局报番开始前、结算界面关闭时清理残留（末尾宝牌/段位语音），避免它们排到番名前先响。
	 */
	public static void clearFan() {
		fanToken++;
		int dropped;
		synchronized (PENDING) {
			java.util.Iterator<Job> it = PENDING.iterator();
			dropped = 0;
			while (it.hasNext()) {
				Job j = it.next();
				if (j.fan()) {
					it.remove();
					dropped++;
					closeQuietly(j.in());
				}
			}
		}
		warnDropped("报番被重置（begin/cancel/清场）", dropped);
	}

	/**
	 * 播一条和牌语音（荣/自摸）：新语音入队即打断尚未播完的前一条（含主通道与并行通道），避免叠音。
	 * 独占一条音频行播放；之后 play()/stopAll() 递增代次时立即中止。无音频或超出可听范围时静默跳过。
	 */
	public static void playConcurrent(String charId, VoiceEvents ev, Vec3 source) {
		if (charId == null || charId.isEmpty())
			return;
		if (worldGain(source) * mcVolume() <= 0.01)
			return;
		InputStream in = VoiceCache.open(charId, ev);
		if (in == null) {
			LogUtils.getLogger().warn("[voice] 无可用语音文件: {} {}（资源包未提供该音频）",
					charId, ev.act());
			return;
		}
		// 先递增代次并清空积压：正在播的上一条（含报番）在帧边界立即中止，避免两段语音重叠
		long gen = ++generation;
		int dropped;
		synchronized (PENDING) {
			dropped = drainPendingLocked();
		}
		warnDropped("并行和牌语音", dropped);
		CONCURRENT.incrementAndGet();
		Thread t = new Thread(() -> {
			try (InputStream src = in) {
				playOwnLine(src, gen, source);
			} catch (Throwable e) {
				LogUtils.getLogger().warn("[voice] 并行播放失败: {}", e.toString());
			} finally {
				CONCURRENT.decrementAndGet();
			}
		}, "riichi-voice-concurrent");
		t.setDaemon(true);
		t.start();
	}

	/** 是否还有语音正在播/待播（结算界面延迟到和牌语音播完再打开用） */
	public static boolean isBusy() {
		if (playing || CONCURRENT.get() > 0)
			return true;
		synchronized (PENDING) {
			return !PENDING.isEmpty();
		}
	}

	/** 在独立音频行上解码播放（供并行播放；代次变化即中止；按音源距离逐帧衰减） */
	private static void playOwnLine(InputStream in, long gen, Vec3 source) throws Exception {
		Bitstream bitstream = new Bitstream(new BufferedInputStream(in, 8192));
		SourceDataLine out = null;
		try {
			Decoder decoder = new Decoder();
			for (;;) {
				if (generation != gen)
					return;
				if (!awaitResume(() -> generation != gen))
					return; // 暂停期间被新播放取代
				Header header = bitstream.readFrame();
				if (header == null)
					break;
				SampleBuffer output = (SampleBuffer) decoder.decodeFrame(header, bitstream);
				if (out == null) {
					float freq = decoder.getOutputFrequency() > 0 ? decoder.getOutputFrequency() : 44100;
					int channels = decoder.getOutputChannels() > 0 ? decoder.getOutputChannels() : 2;
					AudioFormat fmt = new AudioFormat(freq, 16, channels, true, false);
					out = (SourceDataLine) AudioSystem.getLine(new DataLine.Info(SourceDataLine.class, fmt));
					out.open(fmt);
					out.start();
				}
				short[] samples = output.getBuffer();
				int len = output.getBufferLength();
				double gain = worldGain(source);
				if (len > 0 && gain > 0.01)
					out.write(toBytes(samples, len, gain), 0, len * 2);
				bitstream.closeFrame();
			}
			if (out != null && generation == gen) {
				awaitResume(() -> generation != gen);
				out.drain();
			}
		} finally {
			if (out != null) {
				try {
					out.stop();
					out.flush();
					out.close();
				} catch (Throwable ignored) {
				}
			}
			try {
				bitstream.close();
			} catch (Throwable ignored) {
			}
		}
	}

	/** 立即停止当前播放（离开牌桌/清场时用） */
	public static void stopAll() {
		generation++;
		int dropped;
		synchronized (PENDING) {
			dropped = drainPendingLocked();
		}
		warnDropped("停止全部播放", dropped);
	}

	/** 清空积压（调用方须持有 PENDING 锁）；返回被丢弃的报番类任务条数，供诊断日志 */
	private static int drainPendingLocked() {
		int fan = 0;
		while (!PENDING.isEmpty()) {
			Job j = PENDING.poll();
			if (j.fan())
				fan++;
			closeQuietly(j.in());
		}
		return fan;
	}

	/**
	 * 报番语音被中途丢弃时记一条警告。「宝牌漏念」的成因几乎都在这条路径上
	 * （新 act 语音清队列 / begin 重置队列），而这些丢弃原本是静默的，无法事后定位。
	 */
	private static void warnDropped(String reason, int fan) {
		if (fan > 0)
			LogUtils.getLogger().warn("[voice] 报番队列被清空（{}）：丢弃未播语音 {} 条（末尾宝牌等随之中断）",
					reason, fan);
	}

	/**
	 * 预热（客户端启动时调用，立即返回）：后台完成音频子系统初始化与 jlayer 类加载，
	 * 使首次真实播放不再承担这几百毫秒的一次性开销。
	 */
	public static void warmup() {
		Thread t = new Thread(VoicePlayer::warmupTask, "riichi-voice-warmup");
		t.setDaemon(true);
		t.start();
	}

	private static void warmupTask() {
		try {
			// 1) 用一段资源包语音的首帧拿到真实采样格式（同时预热 jlayer 解码类与资源读取）
			AudioFormat fmt = null;
			InputStream in = null;
			java.util.List<String> candidates = VoiceCache.voiceIds();
			if (candidates.isEmpty())
				candidates = VoiceCharacters.BUILTIN_IDS;
			for (String id : candidates) {
				in = VoiceCache.open(id, VoiceEvents.CHI);
				if (in != null)
					break;
			}
			if (in != null) {
				try (InputStream src = in) {
					Bitstream bs = new Bitstream(new BufferedInputStream(src, 8192));
					try {
						Header header = bs.readFrame();
						if (header != null) {
							Decoder d = new Decoder();
							d.decodeFrame(header, bs);
							float freq = d.getOutputFrequency();
							int ch = d.getOutputChannels();
							if (freq > 0 && ch > 0)
								fmt = new AudioFormat(freq, 16, ch, true, false);
						}
					} finally {
						try {
							bs.close();
						} catch (Throwable ignored) {
						}
					}
				}
			}
			if (fmt == null)
				fmt = new AudioFormat(44100f, 16, 2, true, false);
			// 2) 打开常驻音频行（首次打开会初始化混音器，开销最大）
			SourceDataLine l = (SourceDataLine) AudioSystem.getLine(new DataLine.Info(SourceDataLine.class, fmt));
			l.open(fmt);
			l.start();
			synchronized (VoicePlayer.class) {
				line = l;
				lineFormat = fmt;
			}
		} catch (Throwable e) {
			LogUtils.getLogger().warn("[voice] 音频预热失败（首次播放可能略有延迟）: {}", e.toString());
		}
	}

	private static void startWorker() {
		Thread t = worker;
		if (t != null && t.isAlive())
			return;
		synchronized (VoicePlayer.class) {
			if (worker != null && worker.isAlive())
				return;
			worker = new Thread(VoicePlayer::loop, "riichi-voice-player");
			worker.setDaemon(true);
			worker.start();
		}
	}

	private static void loop() {
		for (;;) {
			Job job;
			synchronized (PENDING) {
				while (PENDING.isEmpty()) {
					try {
						PENDING.wait();
					} catch (InterruptedException e) {
						return;
					}
				}
				job = PENDING.poll();
			}
			try {
				playing = true;
				// 该条真正开始播放时回调（报番界面据此让文字与语音同时出现）
				if (!cancelled(job) && job.onStart() != null) {
					try {
						job.onStart().run();
					} catch (Throwable e) {
						LogUtils.getLogger().warn("[voice] 播放开始回调失败: {}", e.toString());
					}
				}
				if (decodeAndWrite(job) && job.onDone() != null)
					job.onDone().run();
			} catch (Throwable e) {
				LogUtils.getLogger().warn("[voice] 播放失败: {}", e.toString());
			} finally {
				playing = false;
				closeQuietly(job.in());
			}
		}
	}

	/** 解码 mp3 逐帧写入常驻音频行；被新播放取代（代次变化）或报番被清掉时中断。完整播完返回 true（供完成回调） */
	private static boolean decodeAndWrite(Job job) throws Exception {
		Bitstream bitstream = new Bitstream(new BufferedInputStream(job.in(), 8192));
		try {
			Decoder decoder = new Decoder();
			for (;;) {
				if (cancelled(job))
					return false;
				if (!awaitResume(() -> cancelled(job)))
					return false; // 暂停期间被取代/报番被清
				Header header = bitstream.readFrame();
				if (header == null)
					break;
				SampleBuffer output = (SampleBuffer) decoder.decodeFrame(header, bitstream);
				SourceDataLine out = lineFor(decoder);
				if (out != null) {
					short[] samples = output.getBuffer();
					int len = output.getBufferLength();
					double gain = worldGain(job.source());
					// 增益为 0（走远/音量调小）也要照常写入静音：否则解码不会被音频行节流，
					// 这一段语音会在几毫秒内"播完"，后续宝牌语音跟着挤到同一瞬间，界面节奏整段塌缩
					if (len > 0)
						out.write(toBytes(samples, len, gain), 0, len * 2);
				}
				bitstream.closeFrame();
			}
			SourceDataLine out = line;
			if (out != null && !cancelled(job)) {
				awaitResume(() -> cancelled(job));
				out.drain();
			}
			return !cancelled(job);
		} finally {
			try {
				bitstream.close();
			} catch (Throwable ignored) {
			}
		}
	}

	/** 该任务是否已被取代：act 语音看播放代次，报番语音另看报番代次（clearFan 可单独中止报番） */
	private static boolean cancelled(Job job) {
		return generation != job.gen() || (job.fan() && fanToken != job.fanToken());
	}

	/** 取与解码输出格式匹配的音频行：常驻行格式一致则复用，否则重开（格式变化极少见） */
	private static SourceDataLine lineFor(Decoder decoder) throws Exception {
		float freq = decoder.getOutputFrequency();
		int channels = decoder.getOutputChannels();
		if (freq <= 0)
			freq = 44100;
		if (channels <= 0)
			channels = 2;
		AudioFormat fmt = new AudioFormat(freq, 16, channels, true, false);
		SourceDataLine cur = line;
		if (cur != null && cur.isOpen() && sameFormat(lineFormat, fmt))
			return cur;
		synchronized (VoicePlayer.class) {
			cur = line;
			if (cur != null && cur.isOpen() && sameFormat(lineFormat, fmt))
				return cur;
			closeLine();
			SourceDataLine fresh = (SourceDataLine) AudioSystem.getLine(new DataLine.Info(SourceDataLine.class, fmt));
			fresh.open(fmt);
			fresh.start();
			line = fresh;
			lineFormat = fmt;
			return fresh;
		}
	}

	private static boolean sameFormat(AudioFormat a, AudioFormat b) {
		return a != null && b != null
				&& a.getSampleRate() == b.getSampleRate()
				&& a.getSampleSizeInBits() == b.getSampleSizeInBits()
				&& a.getChannels() == b.getChannels();
	}

	/** MC 暂停界面（单人 Esc）是否打开；多人不暂停，与原版音效行为一致 */
	private static boolean mcPaused() {
		try {
			Minecraft mc = Minecraft.getInstance();
			return mc != null && mc.isPaused();
		} catch (Throwable t) {
			return false;
		}
	}

	/**
	 * MC 暂停期间挂起解码（原版音效此时静音，语音同步冻结，恢复后从原位置继续）。
	 * 每 50ms 轮询一次；{@code cancelled} 返回 true 时立即中止并返回 false。
	 */
	private static boolean awaitResume(java.util.function.BooleanSupplier cancelled) {
		while (mcPaused()) {
			if (cancelled.getAsBoolean())
				return false;
			try {
				Thread.sleep(50);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return false;
			}
		}
		return true;
	}

	private static void closeLine() {		SourceDataLine l = line;
		line = null;
		if (l == null)
			return;
		try {
			l.stop();
			l.flush();
			l.close();
		} catch (Throwable ignored) {
		}
	}

	private static void closeQuietly(InputStream in) {
		if (in == null)
			return;
		try {
			in.close();
		} catch (Throwable ignored) {
		}
	}

	/**
	 * 原版声音通路音量：主音量 × 玩家分类音量。角色语音虽经 Java Sound 播放（不走 OpenAL），
	 * 但增益跟随游戏内声音设置——游戏声音关闭/调低时语音同步静音，与对局音效一致。
	 */
	private static double mcVolume() {
		try {
			var opts = Minecraft.getInstance().options;
			if (opts == null)
				return 1.0;
			return opts.getSoundSourceVolume(net.minecraft.sounds.SoundSource.MASTER)
					* opts.getSoundSourceVolume(net.minecraft.sounds.SoundSource.PLAYERS);
		} catch (Throwable t) {
			return 1.0;
		}
	}

	/**
	 * 该音源位置当前是否可听（距离 × 游戏音量）。报番只在**整轮开始时**判一次：
	 * 不可听就整轮回退固定节奏（不逐条丢），可听则整轮条目都入队，
	 * 中途走远只是逐帧衰减到静音，不会把排在末尾的宝牌语音"跳过"。
	 */
	public static boolean audible(Vec3 source) {
		return worldGain(source) * mcVolume() > 0.01;
	}

	/**
	 * 世界播报增益（与 MC 音效一致）：音源到本地听者眼睛的距离线性衰减，16 格外静音。
	 * source 为 null 或本地无玩家实体时按满音量（用于非世界场景）。
	 */
	private static double worldGain(Vec3 source) {
		if (source == null)
			return 1.0;
		Minecraft mc = Minecraft.getInstance();
		net.minecraft.world.entity.Entity listener = mc.getCameraEntity() != null ? mc.getCameraEntity() : mc.player;
		if (listener == null)
			return 0.0;
		double dist = Math.sqrt(source.distanceToSqr(listener.getEyePosition()));
		if (dist >= SOUND_RANGE)
			return 0.0;
		return 1.0 - dist / SOUND_RANGE;
	}

	/** short[]（PCM 小端有符号）→ byte[]，供 SourceDataLine.write；按 {@link RichiConfig#VOICE_VOLUME}、距离增益与原版声音设置（主音量×玩家分类）应用音量 */
	private static byte[] toBytes(short[] s, int len, double distanceGain) {
		double gain = RichiConfig.VOICE_VOLUME.get().doubleValue() * distanceGain * mcVolume();
		byte[] b = new byte[len * 2];
		for (int i = 0; i < len; i++) {
			short v = s[i];
			if (gain != 1.0) {
				double g = Math.round(v * gain);
				v = (short) Math.max(-32768, Math.min(32767, g));
			}
			b[i * 2] = (byte) (v & 0xFF);
			b[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
		}
		return b;
	}
}
