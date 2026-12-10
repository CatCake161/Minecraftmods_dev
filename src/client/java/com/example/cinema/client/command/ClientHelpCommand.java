package com.example.cinema.client.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.network.chat.Component;

import java.util.List;

/** In-game command reference. Invoked with {@code /cinema_help} or {@code /cinema help}. */
public final class ClientHelpCommand {
	private static final List<List<String>> PAGES = List.of(
		List.of(
			"§6Cinema 使用帮助 §7(1/7) §fAV 接收器与播放",
			"§e/cinema_play <媒体库相对路径>§f  选择视频或音乐并播放，例如 movies/demo.mp4、music/song.flac",
			"§e/cinema_pause§f  暂停 / 继续；§e/cinema_stop§f  停止",
			"§e/cinema_seek <秒>§f  跳转；§e/cinema_volume <-60..+6 dBFS>§f  音量",
			"§e/cinema_mute§f  静音切换",
			"§e/cinema_receiver info§f  查看接收器状态",
			"§7命令作用于最近的 AV 接收器（需在 16 格内）；默认库 cinema/media/，外部库在接收器 GUI 的 Settings 添加。"
		),
		List.of(
			"§6Cinema 使用帮助 §7(2/7) §f投影仪（客户端）",
			"§e/cinema_projector_client info§f  查看镜头/配对屏幕/灯泡",
			"§e... throw <0.6-4.0>§f  设置投掷比；§e... throw auto§f 自动适配屏幕",
			"§e... focus <0.25-64>§f  手动焦距（米）；§e... focus auto§f 对焦屏幕",
			"§e... keystone <垂直角度> <水平角度>§f  梯形校正，范围 -30..30",
			"§e... brightness <0.01-1.0>§f  亮度；§e... wash <0-1>§f  环境光洗白；§e... power§f  开关灯泡",
			"§7只改最近的客户端投影仪。"
		),
		List.of(
			"§6Cinema 使用帮助 §7(3/7) §f投影仪（服务端/真实方块）",
			"§e/cinema_projector info§f  查看参数",
			"§e/cinema_projector throw <投掷比>§f",
			"§e/cinema_projector focus auto|<米>§f",
			"§e/cinema_projector keystone <垂直角度> <水平角度>§f",
			"§e/cinema_projector brightness <0.01-1.0>§f；§e... wash <0-1>§f  洗白；§e... power§f",
			"§7修改会同步给 LAN 客户端；命令作用于 48 格内最近的投影仪。"
		),
		List.of(
			"§6Cinema 使用帮助 §7(4/7) §f屏幕、投影仪与接收器",
			"§7屏幕由同朝向、同平面的屏幕方块组成；默认 16×16，可在 Mod Menu → Cinema → Config 调整（1..64，硬上限 64×64）。",
			"§7投影仪↔屏幕、接收器↔投影仪、接收器↔扬声器都用线材配对：第一次右键选择设备，第二次右键兼容设备完成连接。",
			"§7潜行右键设备 A 再潜行右键设备 B，只解除两者之间的连接；不再自动寻找最近的屏幕/投影仪。",
			"§7空手右键投影仪/接收器/扬声器打开对应 GUI；手持物品保留原版交互。",
			"§7拆掉投影仪后屏幕保持黑屏；重新放回后需要再用线材配对。",
			"§e/time set midnight§f  测试夜间环境光；§e/time set noon§f  回到正午"
		),
		List.of(
			"§6Cinema 使用帮助 §7(5/7) §f手动 / 自动测试",
			"§7手动模式（不退出、不锁定玩家）：",
			"§f-Dcinema.spike.video=<绝对路径>",
			"§f-Dcinema.spike.manual=true",
			"§7自动模式：把 manual=true 换成 exit=true。",
			"§7测试环境默认固定时间、天气、玩家位置并关闭动物生成；可在 Mod Menu 关闭 spike 修改世界。"
		),
		List.of(
			"§6Cinema 使用帮助 §7(6/7) §f常见问题",
			"§7视频停在最后一帧：/cinema_seek 0 重播。",
			"§7屏幕没画面：确认接收器正在播放、投影仪已配对、屏幕朝向投影仪。",
			"§7每个接收器独立播放；多个接收器可同时播放，音量/静音/seek 互不影响。",
			"§7外部媒体库：接收器 GUI → Settings → 输入文件夹绝对路径 → Add library。",
			"§7Media 页左上角 Library 按钮切换默认库与外部库。",
			"§7真实方块用 /cinema_projector；客户端调参用 /cinema_projector_client。",
			"§e/cinema_audio_spike§f  运行 5.1/OpenAL 测试",
			"§e/cinema_efx_spike§f  运行 A0 EFX/EAXReverb 能力测试",
			"§e/cinema_acoustics§f  输出 A1 房间/材质/扬声器快照",
			"§e/cinema_ir [秒]§f  通过 loopback 测量听者位置 IR（WAV）",
			"§e/cinema_ir export§f  导出 R1 direct / R2 late / R3 low / R4 bands 原始 RIR",
			"§e/cinema_rir [status|on|off|reset]§f  查看/切换 R1 连续 RIR direct 路径（默认关闭）",
			"§e/cinema_rir late [on|off]§f  切换 R2 晚场到物理扬声器映射（默认关闭）",
			"§e/cinema_rir low <bundle|wav>§f  加载预计算低频 RIR（R3a）",
			"§e/cinema_rir low all <bundle>§f  加载并启用每扬声器低频 RIR",
			"§e/cinema_rir low on|off|gain <dB>§f  切换/调整 R3 低频路径",
			"§e/cinema_rir diffraction [on|off|gain <dB>]§f  切换/调整单边缘绕射（默认关闭）",
			"§e/cinema_m0 export [名字]§f  导出 PFFDTD 离线验证包（见 docs/design/M0-PFFDTD-VALIDATION.md）",
			"§7找不到新命令时重启客户端；帮助命令本身不会修改世界。"
		),
		List.of(
			"§6Cinema 使用帮助 §7(7/7) §fFFmpeg 必须安装",
			"§7从 https://www.gyan.dev/ffmpeg/builds/ 下载 full build。",
			"§f<game>/mods/ffmpeg/bin/ffmpeg.exe",
			"§f<game>/mods/ffmpeg/bin/ffprobe.exe",
			"§7也可以放 mods/ffmpeg.exe，或用 -Dcinema.ffmpeg.path=...",
			"§7HDR 默认 720p、SDR 默认 1080p：-Dcinema.video.maxHeight=0 保留原生。",
			"§7硬件解码默认 auto：-Dcinema.ffmpeg.hwaccel=none 可关闭。"
		)
	);

	private ClientHelpCommand() {
	}

	public static void register(CommandDispatcher<FabricClientCommandSource> dispatcher) {
		dispatcher.register(ClientCommandManager.literal("cinema_help")
			.executes(context -> show(context.getSource(), 1))
			.then(ClientCommandManager.argument("page", IntegerArgumentType.integer(1, PAGES.size()))
				.executes(context -> show(context.getSource(),
					IntegerArgumentType.getInteger(context, "page")))));
		dispatcher.register(ClientCommandManager.literal("cinema")
			.executes(context -> show(context.getSource(), 1))
			.then(ClientCommandManager.literal("help")
				.executes(context -> show(context.getSource(), 1))
				.then(ClientCommandManager.argument("page", IntegerArgumentType.integer(1, PAGES.size()))
					.executes(context -> show(context.getSource(),
						IntegerArgumentType.getInteger(context, "page"))))));
	}

	private static int show(FabricClientCommandSource source, int page) {
		List<String> lines = PAGES.get(page - 1);
		for (String line : lines) {
			source.sendFeedback(Component.literal(line));
		}
		if (page < PAGES.size()) {
			source.sendFeedback(Component.literal("§7下一页：/cinema_help " + (page + 1)));
		}
		return 1;
	}
}
