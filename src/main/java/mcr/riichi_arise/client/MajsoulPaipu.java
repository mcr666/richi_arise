package mcr.riichi_arise.client;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import mcr.riichi_arise.block.FengPanBlock;
import mcr.riichi_arise.block.FengPanSmallBlock;
import mcr.riichi_arise.game.MahjongTileNotation;

/**
 * 雀魂牌谱载入（参考 MajsoulPaipuAnalyzer 的解析流程）：
 * 粘贴牌谱链接/uuid → HTTP 拉取 record blob（protobuf）→ 按 liqi.json 动态解码
 * （剥离类型头 + lq.Wrapper 递归展开）→ 转成本 mod 的 .log 牌谱格式（G/S/T/H/E 行）
 * → 交给 {@link PaipuReplay} 在最近的风盘桌上回放。
 * <p>说明：</p>
 * <ul>
 * <li>公开 record blob 只含对局内容（无玩家昵称），座位用 东/南/西/北家 占位；</li>
 * <li>雀魂牌记法（1m/0p/7z，红五 = 0m）与本 mod 记法一致，直接透传；</li>
 * <li>摸牌在 T 行显式记录（第 6 段，同紫水晶备选牌机制），牌山取 RecordNewRound.paishan；</li>
 * <li>若对局并非从东 1 局 0 本场开始，先补等量空局（回放中表现为空白流局），使
 * handIdx 与 局目/庄家推导对齐。</li>
 * </ul>
 */
public final class MajsoulPaipu {
	private MajsoulPaipu() {
	}

	/** 链接/uuid 提取（game.maj-soul.com/?paipu=261212-uuid_账号ID / 裸 uuid） */
	private static final java.util.regex.Pattern UUID_PAT = java.util.regex.Pattern.compile(
			"(?:\\d{6}-)?[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}(?:_\\d+)?");

	/** 网页端版本号源（version.json → v{ver}/config.json → 大关口 → routes） */
	private static final String VERSION_URL = "https://game.maj-soul.com/1/version.json";

	// ==================================================================
	// 入口（牌谱列表界面"雀魂牌谱"按钮，主线程调用）
	// ==================================================================

	/**
	 * 载入雀魂牌谱：提取 uuid → 锚定最近风盘桌 → 后台下载/转换 → 主线程开回放。
	 * <p>输入格式："牌谱链接 账号 密码"（空格分隔；雀魂已关闭匿名获取，登录账号
	 * 用于拉取牌谱，密码仅在内存中做 HMAC 后发送，不作任何存储）。</p>
	 */
	public static void load(String input) {
		Minecraft mc = Minecraft.getInstance();
		String in = input == null ? "" : input.trim();
		var m = UUID_PAT.matcher(in);
		if (!m.find()) {
			msg(mc, "gui.riichi_arise.paipu.majsoul_uuid");
			return;
		}
		String uuid = m.group();
		String[] parts = in.substring(m.end()).trim().split("\\s+");
		String account = parts.length > 0 && !parts[0].isBlank() ? parts[0] : null;
		String password = parts.length > 1 ? parts[1] : null;
		if (account == null || password == null) {
			msg(mc, "gui.riichi_arise.paipu.majsoul_need_login");
			return;
		}
		long anchor = findNearestTable(mc);
		if (anchor == 0) {
			msg(mc, "gui.riichi_arise.paipu.majsoul_table");
			return;
		}
		msg(mc, "gui.riichi_arise.paipu.majsoul_loading");
		Thread t = new Thread(() -> {
			String log;
			try {
				log = convert(fetch(uuid, account, password));
			} catch (Exception e) {
				Component fail = Component.translatable("gui.riichi_arise.paipu.majsoul_fail",
						e.getMessage() == null ? e.toString() : e.getMessage());
				Minecraft.getInstance().execute(() -> msg(Minecraft.getInstance(), fail));
				return;
			}
			Minecraft.getInstance().execute(() -> {
				Minecraft.getInstance().setScreen(null);
				PaipuReplay.open(anchor, log, true, 0, () -> PaipuListScreen.open());
			});
		}, "majsoul-paipu");
		t.setDaemon(true);
		t.start();
	}

	private static void msg(Minecraft mc, String key) {
		if (mc.player != null)
			mc.player.displayClientMessage(Component.translatable(key), false);
	}

	private static void msg(Minecraft mc, Component c) {
		if (mc.player != null)
			mc.player.displayClientMessage(c, false);
	}

	/** 16 格内最近的风盘桌（回放实体锚点）；无则返回 0。只扫已加载区块，避免主线程同步加载区块卡顿 */
	private static long findNearestTable(Minecraft mc) {
		if (mc.player == null || mc.level == null)
			return 0;
		BlockPos center = mc.player.blockPosition();
		BlockPos best = null;
		double bestDist = Double.MAX_VALUE;
		for (BlockPos p : BlockPos.betweenClosed(center.offset(-8, -4, -8), center.offset(8, 4, 8))) {
			if (!mc.level.hasChunkAt(p))
				continue;
			var st = mc.level.getBlockState(p);
			if (st.getBlock() instanceof FengPanBlock || st.getBlock() instanceof FengPanSmallBlock) {
				double d = p.distSqr(center);
				if (d < bestDist) {
					bestDist = d;
					best = p.immutable();
				}
			}
		}
		return best == null ? 0 : best.asLong();
	}

	// ==================================================================
	// 下载（游客登录大厅 WebSocket → fetchGameRecord → data_url / 内联 data）
	// ==================================================================

	private static byte[] fetch(String token, String account, String password) throws Exception {
		initSchema();
		String ver = webVersion(); // 如 "0.11.252.w"
		String cvs = "web-" + ver.replace(".w", "");
		// 1) 版本配置 → 大关口（ip[0].gateways[0].url，如 https://route-2.maj-soul.com）
		JsonObject cfg = JsonParser.parseString(httpGet(
				VERSION_URL.replace("version.json", "v" + ver + "/config.json"))).getAsJsonObject();
		String gw = cfg.getAsJsonArray("ip").get(0).getAsJsonObject().getAsJsonArray("gateways")
				.get(0).getAsJsonObject().get("url").getAsString();
		// 2) 网关路由（data.routes[].domain 形如 route-2.maj-soul.com:443）
		JsonObject routes = JsonParser.parseString(
				httpGet(gw + "/api/clientgate/routes?platform=Web&version=" + ver)).getAsJsonObject();
		var arr = routes.getAsJsonObject("data").getAsJsonArray("routes");
		Exception last = null;
		int tried = 0;
		for (var r : arr) {
			JsonObject ro = r.getAsJsonObject();
			if (!ro.has("ssl") || !ro.get("ssl").getAsBoolean())
				continue;
			if (++tried > 3)
				break;
			try {
				return lobbyFetch("wss://" + ro.get("domain").getAsString() + "/gateway",
						ro.get("id").getAsString(), token, cvs, account, password);
			} catch (InterruptedException e) {
				throw e;
			} catch (Exception e) {
				last = e;
			}
		}
		throw last != null ? last : new IOException("no usable gateway route");
	}

	private static String httpGet(String url) throws Exception {
		HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15)).GET().build();
		HttpResponse<String> resp = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
		if (resp.statusCode() != 200)
			throw new IOException("HTTP " + resp.statusCode() + " for " + url);
		return resp.body();
	}

	/** 网页端版本号（version.json → "0.11.252.w"） */
	private static String webVersion() throws Exception {
		var m = java.util.regex.Pattern.compile("\"version\"\\s*:\\s*\"([^\"]+)\"")
				.matcher(httpGet(VERSION_URL));
		if (!m.find())
			throw new IOException("bad version.json");
		return m.group(1);
	}

	/** 大厅会话：路由连接 → 账号登录 → fetchGameRecord → 内联 data 或 data_url 下载 */
	private static byte[] lobbyFetch(String gateway, String routeId, String token, String cvs,
			String account, String password) throws Exception {
		LinkedBlockingQueue<byte[]> frames = new LinkedBlockingQueue<>();
		WebSocket ws = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build()
				.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(15))
				.buildAsync(URI.create(gateway), new WebSocket.Listener() {
					private final ByteArrayOutputStream buf = new ByteArrayOutputStream();

					@Override
					public void onOpen(WebSocket w) {
						w.request(1);
					}

					@Override
					public CompletionStage<?> onBinary(WebSocket w, ByteBuffer data, boolean last) {
						byte[] b = new byte[data.remaining()];
						data.get(b);
						buf.write(b, 0, b.length);
						if (last) {
							frames.add(buf.toByteArray());
							buf.reset();
						}
						w.request(1);
						return null;
					}
				}).join();

		try {
			// 路由连接（握手成功后必须先过路由，否则后续 RPC 不响应）
			byte[] rcReq = concat(pbUint(2, 2), concat(pbString(3, routeId),
					concat(pbUint(4, System.currentTimeMillis()), pbString(6, "Web"))));
			Map<String, Object> rc = send(ws, frames, 1, "lq.Route.requestConnection", rcReq);
			if (num(rc.get("result")) != 1)
				throw new IOException("route connect failed: " + rc.get("result"));

			// 账号登录（password = HMAC-SHA256(key="lailai")；device.is_browser=true；密码仅内存中处理，不存储）
			byte[] device = pbUint(5, 1); // ClientDeviceInfo{is_browser=true}
			byte[] loginReq = concat(pbString(1, account), concat(pbString(2, hmacPassword(password)),
					concat(pbBytes(4, device), concat(pbString(5, java.util.UUID.randomUUID().toString()),
							concat(pbUint(7, 1), concat(pbUint(8, 2), pbString(11, cvs)))))));
			Map<String, Object> login = send(ws, frames, 2, "lq.Lobby.login", loginReq);
			Map<String, Object> err = asMap(login.get("error"));
			if (num(err.get("code")) != 0)
				throw new IOException("login error " + num(err.get("code")) + "（账号或密码错误）");

			// fetchGameRecord（game_uuid 带账号后缀失败时去掉后缀重试）
			byte[] reqBody = concat(pbString(1, token), pbString(2, cvs));
			Map<String, Object> rec = send(ws, frames, 3, "lq.Lobby.fetchGameRecord", reqBody);
			err = asMap(rec.get("error"));
			if (num(err.get("code")) != 0 && token.contains("_")) {
				rec = send(ws, frames, 4, "lq.Lobby.fetchGameRecord",
						concat(pbString(1, token.substring(0, token.indexOf('_'))), pbString(2, cvs)));
				err = asMap(rec.get("error"));
			}
			if (num(err.get("code")) != 0)
				throw new IOException("paipu error " + num(err.get("code")) + "（不存在或未归档）");

			Object data = rec.get("data");
			if (data instanceof byte[] b && b.length > 250)
				return b;
			String url = str(rec.get("data_url"));
			if (url.isEmpty())
				throw new IOException("no paipu data in response");
			return download(url);
		} finally {
			ws.sendClose(WebSocket.NORMAL_CLOSURE, "").join();
		}
	}

	/** 雀魂登录密码哈希：HMAC-SHA256(key="lailai", msg=password).hexdigest() */
	private static String hmacPassword(String pwd) throws Exception {
		javax.crypto.spec.SecretKeySpec key = new javax.crypto.spec.SecretKeySpec(
				"lailai".getBytes(StandardCharsets.UTF_8), "HmacSHA256");
		javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
		mac.init(key);
		byte[] d = mac.doFinal(pwd.getBytes(StandardCharsets.UTF_8));
		StringBuilder sb = new StringBuilder(64);
		for (byte b : d)
			sb.append(String.format("%02x", b));
		return sb.toString();
	}

	/** 发送请求帧并等待匹配 id 的响应帧（剥 3 字节头 + Wrapper，按服务方法名解析响应类型） */
	private static Map<String, Object> send(WebSocket ws, LinkedBlockingQueue<byte[]> frames, int id,
			String method, byte[] data) throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		out.write(0x02);
		out.write(id & 0xFF);
		out.write((id >> 8) & 0xFF);
		byte[] w = concat(pbString(1, "." + method), pbBytes(2, data)); // 新协议方法名带前导点 ".lq.X"
		out.write(w, 0, w.length);
		ws.sendBinary(ByteBuffer.wrap(out.toByteArray()), true);

		long deadline = System.currentTimeMillis() + 20_000;
		while (System.currentTimeMillis() < deadline) {
			byte[] frame = frames.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS);
			if (frame == null || frame.length < 3)
				continue;
			int frameId = (frame[1] & 0xFF) | (frame[2] & 0xFF) << 8;
			if (frame[0] != 0x03 || frameId != id)
				continue; // 服务端推送/其他响应：跳过
			Map<String, Object> wrapper = decodeMsg(Arrays.copyOfRange(frame, 3, frame.length), "lq.Wrapper");
			byte[] inner = wrapper.get("data") instanceof byte[] b ? b : null;
			String name = normalizeName(str(wrapper.get("name")));
			// 响应 Wrapper 应带方法名；个别响应可能未包 Wrapper（直接是响应消息本体）
			String type = responseTypeOf(name.isEmpty() ? method : name);
			if (inner == null || type == null) {
				if (type == null)
					throw new IOException("unknown response type for '" + name + "' (" + method + ")");
				return decodeMsg(Arrays.copyOfRange(frame, 3, frame.length), type);
			}
			// 响应消息不做 bytes 字段展开（ResGameRecord.data 必须保持原始 blob）
			return decodeMsg(inner, type);
		}
		throw new IOException("response timeout (" + method + ")");
	}

	/** 服务名方法 → 响应类型全名 */
	private static String responseTypeOf(String methodName) {
		String t = SERVICE_RESPONSES.get(methodName);
		return t == null ? null : resolveName(t);
	}

	private static byte[] download(String url) throws Exception {
		HttpRequest req = HttpRequest.newBuilder(URI.create(url))
				.timeout(Duration.ofSeconds(30)).GET().build();
		HttpResponse<byte[]> resp = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofByteArray());
		if (resp.statusCode() != 200)
			throw new IOException("HTTP " + resp.statusCode());
		byte[] data = resp.body();
		if (data.length <= 250)
			throw new IOException("paipu not archived (too short)"); // 短包是未归档错误信息
		return data;
	}

	// ---- protobuf 最小编码（请求侧只用到 string/bytes 字段）----

	private static byte[] pbVarint(long v) {
		ByteArrayOutputStream o = new ByteArrayOutputStream(10);
		while (true) {
			if ((v & ~0x7F) == 0) {
				o.write((int) v);
				return o.toByteArray();
			}
			o.write((int) ((v & 0x7F) | 0x80));
			v >>>= 7;
		}
	}

	private static byte[] pbUint(int field, long v) {
		return concat(pbVarint(field << 3), pbVarint(v));
	}

	private static byte[] concat(byte[] a, byte[] b) {
		byte[] r = Arrays.copyOf(a, a.length + b.length);
		System.arraycopy(b, 0, r, a.length, b.length);
		return r;
	}

	private static byte[] pbString(int field, String s) {
		return concat(pbVarint(field << 3 | 2), concat(pbVarint(s.length()), s.getBytes(StandardCharsets.UTF_8)));
	}

	private static byte[] pbBytes(int field, byte[] b) {
		return concat(pbVarint(field << 3 | 2), concat(pbVarint(b.length), b));
	}

	// ==================================================================
	// protobuf 解码（liqi.json 驱动的通用 wire-format 解码器）
	// ==================================================================

	/** 字段定义：名称/编号/类型/repeated */
	private record PField(String name, int id, String type, boolean repeated) {
	}

	/** 完整消息名 → 编号字段表 */
	private static Map<String, Map<Integer, PField>> SCHEMA;

	/** 服务方法全名 → 响应类型名（"lq.Lobby.fetchGameRecord" → "ResGameRecord"） */
	private static Map<String, String> SERVICE_RESPONSES;

	private static void initSchema() throws IOException {
		if (SCHEMA != null)
			return;
		try (var in = MajsoulPaipu.class.getResourceAsStream("/assets/riichi_arise/majsoul/liqi.json")) {
			if (in == null)
				throw new IOException("liqi.json missing in resources");
			JsonObject root = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8))
					.getAsJsonObject();
			SCHEMA = new HashMap<>();
			SERVICE_RESPONSES = new HashMap<>();
			walkSchema(root, "");
		} catch (IOException e) {
			throw e;
		} catch (Exception e) {
			throw new IOException("bad liqi.json: " + e);
		}
	}

	/** 递归注册消息/服务定义（含嵌套 message） */
	private static void walkSchema(JsonObject node, String path) {
		if (node.has("fields")) {
			Map<Integer, PField> fields = new HashMap<>();
			for (var e : node.getAsJsonObject("fields").entrySet()) {
				JsonObject f = e.getValue().getAsJsonObject();
				int id = f.get("id").getAsInt();
				String type = f.has("type") ? f.get("type").getAsString() : "bytes";
				boolean rep = f.has("rule") && "repeated".equals(f.get("rule").getAsString());
				fields.put(id, new PField(e.getKey(), id, type, rep));
			}
			SCHEMA.put(path, fields);
		}
		if (node.has("methods")) {
			for (var e : node.getAsJsonObject("methods").entrySet()) {
				JsonObject m = e.getValue().getAsJsonObject();
				if (m.has("responseType"))
					SERVICE_RESPONSES.put(path + "." + e.getKey(), m.get("responseType").getAsString());
			}
		}
		if (node.has("nested")) {
			for (var e : node.getAsJsonObject("nested").entrySet()) {
				if (e.getValue().isJsonObject())
					walkSchema(e.getValue().getAsJsonObject(), path.isEmpty() ? e.getKey() : path + "." + e.getKey());
			}
		}
	}

	/** 类型名规范化：".lq.X" → "lq.X" */
	private static String normalizeName(String name) {
		return name.startsWith(".") ? name.substring(1) : name;
	}

	/** 消息类型解析（引用可能是全名或 lq 包内短名；enum/未知类型返回 null，按标量处理） */
	private static Map<Integer, PField> fieldsOf(String type) {
		type = normalizeName(type);
		Map<Integer, PField> f = SCHEMA.get(type);
		if (f == null)
			f = SCHEMA.get("lq." + type);
		return f;
	}

	private static int readVarint(byte[] d, int[] i) {
		int result = 0, shift = 0;
		while (i[0] < d.length) {
			int b = d[i[0]++] & 0xFF;
			result |= (b & 0x7F) << shift;
			if ((b & 0x80) == 0)
				break;
			shift += 7;
		}
		return result;
	}

	/** 解码一个消息为 Map（键 = 字段名，repeated = List；键 "$$name" 为消息类型名） */
	private static Map<String, Object> decodeMsg(byte[] data, String typeName) throws IOException {
		Map<String, Object> out = new HashMap<>();
		out.put("$$name", typeName);
		Map<Integer, PField> fields = fieldsOf(typeName);
		if (fields == null)
			return out;
		int[] i = { 0 };
		while (i[0] < data.length) {
			int tag = readVarint(data, i);
			int fieldNo = tag >>> 3, wt = tag & 7;
			PField f = fields.get(fieldNo);
			Object v;
			switch (wt) {
				case 0 -> v = (long) readVarint(data, i);
				case 1 -> v = readFixed(data, i, 8);
				case 5 -> v = readFixed(data, i, 4);
				case 2 -> {
					int len = readVarint(data, i);
					if (len < 0 || i[0] + len > data.length)
						throw new IOException("bad submessage length");
					byte[] sub = Arrays.copyOfRange(data, i[0], i[0] + len);
					i[0] += len;
					v = sub;
					if (f != null && fieldsOf(f.type) != null)
						v = decodeMsg(sub, resolveName(f.type));
					else if (f != null && f.repeated && isNumericType(f.type))
						v = decodePacked(sub, f.type);
					else if (f != null && "string".equals(f.type))
						v = new String(sub, StandardCharsets.UTF_8);
				}
				default -> throw new IOException("bad wire type " + wt);
			}
			if (f == null)
				continue;
			if (f.repeated()) {
				List<Object> l = out.get(f.name()) instanceof List<?> list ? new ArrayList<>(list) : new ArrayList<>();
				l.add(v);
				out.put(f.name(), l);
			} else if (!out.containsKey(f.name()))
				out.put(f.name(), v);
		}
		return out;
	}

	/** 类型引用解析为 schema 全名（lq. 前缀兜底） */
	private static String resolveName(String type) {
		type = normalizeName(type);
		return SCHEMA.containsKey(type) ? type : SCHEMA.containsKey("lq." + type) ? "lq." + type : type;
	}

	private static boolean isNumericType(String t) {
		return switch (t) {
			case "int32", "int64", "uint32", "uint64", "sint32", "sint64", "bool", "float", "double",
					"fixed32", "fixed64", "sfixed32", "sfixed64" -> true;
			default -> false;
		};
	}

	private static Object readFixed(byte[] d, int[] i, int size) {
		if (i[0] + size > d.length)
			return 0L;
		long v = 0;
		for (int k = size - 1; k >= 0; k--)
			v = v << 8 | (d[i[0] + k] & 0xFF);
		i[0] += size;
		return size == 4 ? (long) Float.intBitsToFloat((int) v) : Double.doubleToLongBits(Double.longBitsToDouble(v));
	}

	/** packed repeated 标量（连续 varint / fixed） */
	private static List<Object> decodePacked(byte[] d, String type) {
		List<Object> out = new ArrayList<>();
		int[] i = { 0 };
		if ("float".equals(type) || "fixed32".equals(type) || "sfixed32".equals(type)) {
			while (i[0] + 4 <= d.length)
				out.add(readFixed(d, i, 4));
		} else if ("double".equals(type) || "fixed64".equals(type) || "sfixed64".equals(type)) {
			while (i[0] + 8 <= d.length)
				out.add(readFixed(d, i, 8));
		} else {
			while (i[0] < d.length)
				out.add((long) readVarint(d, i));
		}
		return out;
	}

	/** 顶层：剥离 ≤3 的类型头字节 → lq.Wrapper → 按 name 递归解码 */
	private static Map<String, Object> decodeAny(byte[] raw) throws IOException {
		if (raw.length > 0 && (raw[0] & 0xFF) <= 3)
			raw = Arrays.copyOfRange(raw, 1, raw.length);
		return unwrap(raw);
	}

	/** bytes → 按 lq.Wrapper 解出 name/data，再按 name 解码内层消息 */
	private static Map<String, Object> unwrap(byte[] raw) throws IOException {
		Map<String, Object> w = decodeMsg(raw, "lq.Wrapper");
		String name = str(w.get("name"));
		byte[] data = w.get("data") instanceof byte[] b ? b : null;
		if (name != null && !name.isEmpty() && data != null)
			return decodeNamed(data, name);
		return w;
	}

	/** 解码指定类型消息，并把其 bytes 字段按 Wrapper 递归展开（同 Protobuf2Object 行为） */
	private static Map<String, Object> decodeNamed(byte[] data, String name) throws IOException {
		Map<String, Object> msg = decodeMsg(data, name);
		Map<Integer, PField> fields = fieldsOf(name);
		if (fields == null)
			return msg;
		for (PField f : fields.values()) {
			if (!"bytes".equals(f.type()) || !msg.containsKey(f.name()))
				continue;
			Object v = msg.get(f.name());
			if (f.repeated()) {
				List<Object> l = new ArrayList<>();
				for (Object o : list(v))
					l.add(tryUnwrap(o));
				msg.put(f.name(), l);
			} else {
				Object d = tryUnwrap(v);
				if (d != null)
					msg.put(f.name(), d);
			}
		}
		return msg;
	}

	/** bytes → Wrapper 展开（失败保持原 bytes） */
	private static Object tryUnwrap(Object o) {
		if (!(o instanceof byte[] b) || b.length == 0)
			return o;
		try {
			return unwrap(b);
		} catch (Exception e) {
			return o;
		}
	}

	// ==================================================================
	// 记录访问容错助手
	// ==================================================================

	@SuppressWarnings("unchecked")
	private static Map<String, Object> asMap(Object o) {
		return o instanceof Map<?, ?> m ? (Map<String, Object>) m : new HashMap<>();
	}

	private static List<Object> list(Object o) {
		if (o instanceof List<?> l)
			return (List<Object>) l;
		if (o == null || o instanceof byte[])
			return List.of();
		return List.of(o);
	}

	private static String str(Object o) {
		if (o instanceof String s)
			return s;
		if (o instanceof byte[] b)
			return new String(b, StandardCharsets.UTF_8);
		return "";
	}

	private static int num(Object o) {
		return o instanceof Number n ? n.intValue() : 0;
	}

	private static boolean flag(Object o) {
		return o instanceof Boolean b && b || o instanceof Number n && n.longValue() != 0;
	}

	// ==================================================================
	// record blob → 本 mod .log 格式
	// ==================================================================

	/** blob → G/S/T/H/E 行文本（供 PaipuReplay 直接回放） */
	private static String convert(byte[] blob) throws IOException {
		initSchema();
		Map<String, Object> game = decodeAny(blob);
		// 旧格式 records（bytes 数组，已在解码层展开）；新格式 actions[].result（bytes → Wrapper）
		List<Object> records = new ArrayList<>(list(game.get("records")));
		if (records.isEmpty()) {
			for (Object a : list(game.get("actions"))) {
				Map<String, Object> am = asMap(a);
				Object res = am.get("result");
				if (res instanceof byte[] b && b.length > 0) {
					Object d = tryUnwrap(b);
					if (d instanceof Map<?, ?>)
						records.add(d);
				}
			}
		}
		if (records.isEmpty())
			throw new IOException("no records in blob");

		// 按局切分（RecordNewRound 开新局）
		List<List<Map<String, Object>>> hands = new ArrayList<>();
		List<Map<String, Object>> cur = null;
		for (Object r : records) {
			Map<String, Object> m = asMap(r);
			if (str(m.get("$$name")).endsWith("RecordNewRound")) {
				cur = new ArrayList<>();
				hands.add(cur);
			}
			if (cur != null)
				cur.add(m);
		}
		if (hands.isEmpty())
			throw new IOException("no hands in blob");

		int pc = list(asMap(hands.get(0).get(0)).get("scores")).size();
		if (pc != 3 && pc != 4)
			pc = 4;
		int per = pc == 3 ? 3 : 4; // 每风局数（三麻 3 局/风）
		StringBuilder sb = new StringBuilder();

		// G 行：公开 blob 无昵称，用方位占位；点数取首局 scores
		String[] names = { "东家", "南家", "西家", "北家" };
		int[] startPoints = new int[4];
		List<Object> scores0 = list(asMap(hands.get(0).get(0)).get("scores"));
		for (int i = 0; i < 4; i++)
			startPoints[i] = i < scores0.size() ? num(scores0.get(i)) : 0;
		int[] curPoints = startPoints.clone();
		sb.append("G|0|").append(hands.size());
		for (int i = 0; i < pc; i++)
			sb.append('|').append(names[i]);
		for (int i = pc; i < 4; i++)
			sb.append("|-");
		for (int i = 0; i < 4; i++)
			sb.append('|').append(startPoints[i]);
		sb.append('\n');

		int written = 0; // 已写手数（含补位空局）
		for (int hi = 0; hi < hands.size(); hi++) {
			List<Map<String, Object>> hand = hands.get(hi);
			Map<String, Object> nr = asMap(hand.get(0));
			int chang = num(nr.get("chang")), ju = num(nr.get("ju")), ben = num(nr.get("ben"));
			int round = chang * per + ju;
			// 补位空局：使 handIdx 与 局目/庄家推导（handIdx%pc / handIdx/pc）对齐
			while (written < round) {
				sb.append(dummyHand(pc)).append('\n');
				written++;
			}
			sb.append(realHand(hand, nr, hi + 1, pc, ben, curPoints)).append('\n');
			written++;
		}

		// E 行：终局点数（最后一局的结算分数）
		sb.append("E|");
		for (int i = 0; i < 4; i++)
			sb.append(i > 0 ? "," : "").append(curPoints[i]);
		return sb.toString();
	}

	/** 补位空局（13 张未知牌 + 空牌山，回放表现为无事件的流局） */
	private static String dummyHand(int pc) {
		String hidden = "?".repeat(13);
		int wallSize = (pc == 3 ? 108 : 136) - 14 - 13 * pc;
		return "S|" + hidden + "|" + hidden + "|" + hidden + "|" + (pc == 3 ? "" : hidden)
				+ "|" + "?".repeat(wallSize) + "|" + "?".repeat(10) + "|" + "?".repeat(4);
	}

	/**
	 * 一局 → S 行 + T/H 行。
	 * state：ldseat = 最后切牌者；pendingDraw = 各家待记录的摸牌；sticks = 桌面立直棒。
	 */
	private static String realHand(List<Map<String, Object>> hand, Map<String, Object> nr, int handNo,
			int pc, int ben, int[] curPoints) {
		StringBuilder sb = new StringBuilder();
		int[] pendingDraw = { -1, -1, -1, -1 }; // 待写进下一条 d 行的摸牌码，-1 = 无
		int ldseat = -1; // 最后切牌者（荣和放铳席 / 鸣牌来源席）
		int sticks = num(nr.get("liqibang")); // 桌面立直棒（含本局宣言）

		// ---- S 行 ----
		int base = pc == 3 ? 108 : 136;
		// 预扫描：最终宝牌指示（doras 字段是累计数组，取最后非空）与摸牌总数
		List<Object> indicators = new ArrayList<>();
		int draws = 0;
		for (Map<String, Object> m : hand) {
			List<Object> doras = list(m.get("doras"));
			if (!doras.isEmpty())
				indicators = doras;
			if (str(m.get("$$name")).endsWith("RecordDealTile"))
				draws++;
		}
		// 四家配牌（三麻第 4 席空）
		String[] hands = new String[4];
		for (int i = 0; i < 4; i++)
			hands[i] = i < pc ? joinTiles(nr.get("tiles" + i)) : "";
		// 牌山：优先 paishan（含后续摸牌，T 行显式摸牌从中扣减）；否则未知牌占位
		String wallStr = str(nr.get("paishan"));
		List<Integer> wall = new ArrayList<>();
		try {
			wall.addAll(MahjongTileNotation.parse(wallStr));
		} catch (Exception ignored) {
		}
		int wallSize = base - 14 - 13 * pc - draws;
		while (wall.size() > wallSize)
			wall.remove(0); // paishan 可能含王牌区，从牌头裁掉
		while (wall.size() < wallSize)
			wall.add(-1); // 不足补未知牌（显式摸牌不依赖牌山顺序）
		// 宝牌堆 10 张：2i = 底张(里宝占位 "?")，2i+1 = 指示牌
		StringBuilder doraStack = new StringBuilder();
		for (int i = 0; i < 5; i++)
			doraStack.append('?').append(i < indicators.size() ? str(indicators.get(i)) : "?");
		sb.append("S|").append(hands[0]).append('|').append(hands[1]).append('|').append(hands[2])
				.append('|').append(hands[3]).append('|').append(MahjongTileNotation.format(wall))
				.append('|').append(doraStack).append("|????").append('\n');

		// ---- 事件 ----
		for (int ei = 1; ei < hand.size(); ei++) {
			Map<String, Object> m = hand.get(ei);
			String type = str(m.get("$$name"));
			int seat = num(m.get("seat"));
			if (type.endsWith("RecordDealTile")) {
				// 摸牌：暂存，写进该家下一条 d 行第 6 段（回放显式加进手牌）
				pendingDraw[seat] = tileCode(str(m.get("tile")));
				continue;
			}
			if (type.endsWith("RecordDiscardTile")) {
				String tile = str(m.get("tile"));
				boolean riichi = flag(m.get("is_liqi")) || flag(m.get("is_wliqi"));
				int draw = pendingDraw[seat];
				pendingDraw[seat] = -1;
				sb.append("T|").append(seat).append("|d|").append(tile).append(riichi ? "|r|" : "||");
				if (draw >= 0)
					sb.append(draw);
				sb.append('\n');
				ldseat = seat;
				continue;
			}
			if (type.endsWith("RecordChiPengGang")) {
				int kind = num(m.get("type")); // 0=吃 1=碰 2=明杠
				String act = kind == 0 ? "c" : kind == 1 ? "p" : "k";
				int from = ldseat;
				if (from < 0 && !list(m.get("froms")).isEmpty())
					from = num(list(m.get("froms")).get(0));
				sb.append("T|").append(seat).append('|').append(act).append('|')
						.append(joinTiles(m.get("tiles"))).append('|').append(Math.max(0, from)).append('\n');
				pendingDraw[seat] = -1;
				continue;
			}
			if (type.endsWith("RecordAnGangAddGang")) {
				String tile = str(m.get("tiles"));
				boolean ankan = num(m.get("type")) == 3;
				String detail = ankan ? quadNotation(tile) : tile;
				sb.append("T|").append(seat).append('|').append(ankan ? "a" : "g").append('|')
						.append(detail).append('\n');
				pendingDraw[seat] = -1;
				continue;
			}
			if (type.endsWith("RecordBaBei")) {
				sb.append("T|").append(seat).append("|b|4z").append('\n');
				continue;
			}
			if (type.endsWith("RecordHule")) {
				for (Object h : list(m.get("hules"))) {
					Map<String, Object> hu = asMap(h);
					int win = num(hu.get("seat"));
					boolean zimo = flag(hu.get("zimo"));
					int han = 0;
					List<String> yaku = new ArrayList<>();
					boolean yiman = flag(hu.get("yiman"));
					for (Object f : list(hu.get("fans"))) {
						Map<String, Object> fan = asMap(f);
						int v = num(fan.get("val")) * (yiman ? 13 : 1);
						han += v;
						String n = str(fan.get("name"));
						yaku.add(n.isEmpty() ? "役" + num(fan.get("id")) : n);
					}
					int fu = num(hu.get("fu"));
					String yakuStr = String.join("、", yaku);
					if (zimo) {
						sb.append("H|").append(handNo).append("|t|").append(win)
								.append('|').append(han).append('|').append(fu)
								.append('|').append(yakuStr).append("||").append('\n');
					} else {
						int pay = num(hu.get("point_rong")) + 100 * ben * (pc - 1) + 1000 * sticks;
						sticks = 0; // 立直棒归第一家荣和者
						sb.append("H|").append(handNo).append("|r|").append(win)
								.append('|').append(Math.max(0, ldseat))
								.append('|').append(han).append('|').append(fu)
								.append('|').append(pay).append('|').append(yakuStr).append("||").append('\n');
					}
				}
				List<Object> scores = list(m.get("scores"));
				for (int i = 0; i < scores.size() && i < 4; i++)
					curPoints[i] = num(scores.get(i));
				continue;
			}
			if (type.endsWith("RecordNoTile")) {
				int mask = 0;
				String[] waits = new String[4];
				List<Object> players = list(m.get("players"));
				for (int i = 0; i < players.size() && i < 4; i++) {
					Map<String, Object> p = asMap(players.get(i));
					if (flag(p.get("tingpai"))) {
						mask |= 1 << i;
						StringBuilder w = new StringBuilder();
						for (Object t : list(p.get("tings")))
							w.append(str(asMap(t).get("tile")));
						waits[i] = w.toString();
					}
				}
				sb.append("H|").append(handNo).append("|d|").append(mask);
				for (int i = 0; i < pc; i++)
					if ((mask & 1 << i) != 0)
						sb.append('|').append(waits[i] == null ? "" : waits[i]);
				sb.append('\n');
				for (Object s : list(m.get("scores"))) {
					Map<String, Object> si = asMap(s);
					int st = num(si.get("seat"));
					if (st >= 0 && st < 4) {
						int delta = 0;
						for (Object d : list(si.get("delta_scores")))
							delta += num(d);
						curPoints[st] = num(si.get("old_scores")) + delta;
					}
				}
				continue;
			}
			if (type.endsWith("RecordLiuJu")) {
				if (num(m.get("type")) == 1)
					sb.append("T|").append(seat).append("|q|").append('\n');
				else
					sb.append("H|").append(handNo).append("|d|0").append('\n');
			}
		}
		return sb.toString();
	}

	/** tiles 字段（字符串数组）→ 记法串（"1m2m…"，雀魂记法与本 mod 一致） */
	private static String joinTiles(Object tiles) {
		StringBuilder sb = new StringBuilder();
		for (Object t : list(tiles))
			sb.append(str(t));
		return sb.toString();
	}

	/** 暗杠四张记法（雀魂只给单张；红五开头时补普通五） */
	private static String quadNotation(String tile) {
		if (tile.length() == 2 && tile.charAt(0) == '0')
			return tile + tile.charAt(1) + "555" + tile.charAt(1); // "0m" → "0555m"
		return tile + tile + tile + tile;
	}

	/** 单张记法 → 牌面代码（解析失败返回 -1） */
	private static int tileCode(String tile) {
		try {
			List<Integer> codes = MahjongTileNotation.parse(tile);
			return codes.isEmpty() ? -1 : codes.get(0);
		} catch (Exception e) {
			return -1;
		}
	}
}
