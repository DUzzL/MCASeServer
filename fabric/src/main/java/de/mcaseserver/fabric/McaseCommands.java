package de.mcaseserver.fabric;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import de.mcaseserver.web.auth.AuthService;
import de.mcaseserver.web.auth.OpSnapshot;
import de.mcaseserver.web.auth.Session;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;
import net.minecraft.ChatFormatting;
import de.mcaseserver.fabric.mixin.CommandSourceStackAccessor;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.rcon.RconConsoleSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code /mcaseserver} administration commands. Feedback that contains links or tokens is sent only to the executing
 * source ({@code sendSystemMessage}), never broadcast to other operators.
 */
final class McaseCommands {
	private static final Logger LOGGER = LoggerFactory.getLogger("MCASeServer");

	private final Supplier<PanelRuntime> runtime;

	McaseCommands(Supplier<PanelRuntime> runtime) {
		this.runtime = runtime;
	}

	void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		dispatcher.register(Commands.literal("mcaseserver")
				.requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
				// Status shows the panel address and session counts: only for owners (operator level 4).
				.then(Commands.literal("status").requires(Commands.hasPermission(Commands.LEVEL_OWNERS))
						.executes(this::status))
				.then(Commands.literal("setup")
						.executes(ctx -> setup(ctx, null))
						.then(Commands.argument("player", StringArgumentType.word())
								.requires(Commands.hasPermission(Commands.LEVEL_OWNERS))
								.executes(ctx -> setup(ctx, StringArgumentType.getString(ctx, "player")))))
				.then(Commands.literal("login").executes(this::login))
				.then(Commands.literal("sessions")
						.then(Commands.literal("list").executes(this::sessionsList))
						.then(Commands.literal("revoke-all").requires(Commands.hasPermission(Commands.LEVEL_OWNERS))
								.executes(this::revokeAll))
						.then(Commands.literal("revoke")
								.then(Commands.argument("player", StringArgumentType.word())
										.executes(ctx -> revoke(ctx, StringArgumentType.getString(ctx, "player"))))))
				.then(Commands.literal("totp").requires(Commands.hasPermission(Commands.LEVEL_OWNERS))
						.then(Commands.literal("reset")
								.then(Commands.argument("player", StringArgumentType.word())
										.executes(ctx -> totpReset(ctx, StringArgumentType.getString(ctx, "player"))))))
				.then(Commands.literal("account").requires(Commands.hasPermission(Commands.LEVEL_OWNERS))
						.then(Commands.literal("remove")
								.then(Commands.argument("player", StringArgumentType.word())
										.executes(ctx -> accountRemove(ctx, StringArgumentType.getString(ctx, "player"))))))
				.then(Commands.literal("reload-tls").requires(Commands.hasPermission(Commands.LEVEL_OWNERS))
						.executes(this::reloadTls)));
	}

	// ------------------------------------------------------------------ helpers

	/**
	 * Who really issued a command. A player counts only if the command output goes to that same player and the source
	 * entity is that player: {@code execute as <player>} keeps the caller's output, so it never impersonates the
	 * target. The console means the server console or RCON without a source entity. Everything else (command blocks,
	 * functions, {@code execute as} chains) is neither.
	 */
	private record Caller(ServerPlayer player, boolean console) {
		boolean isPlayer() {
			return player != null;
		}
	}

	// Identity check on purpose: the output must be the very same player object as the source entity.
	@SuppressWarnings("ReferenceEquality")
	private static Caller caller(CommandSourceStack source) {
		CommandSource output = ((CommandSourceStackAccessor) source).mcaseserver$output();
		if (output instanceof ServerPlayer player && source.getEntity() == player) {
			return new Caller(player, false);
		}
		boolean console = (output instanceof MinecraftServer || output instanceof RconConsoleSource)
				&& source.getEntity() == null;
		return new Caller(null, console);
	}

	/** Running panel or null (with an error sent to the source); only authorized players and the console pass. */
	private PanelRuntime panel(CommandSourceStack source) {
		PanelRuntime panel = runtime.get();
		if (panel == null || !panel.running()) {
			source.sendFailure(Component.literal("MCASeServer-Panel ist nicht aktiv. Siehe Server-Log."));
			return null;
		}
		Caller caller = caller(source);
		if (!caller.console() && (!caller.isPlayer() || !isAuthorizedPlayer(panel, caller.player()))) {
			source.sendFailure(Component.literal("Nur Operatoren mit ausreichender Stufe (direkt, nicht über execute "
					+ "oder Befehlsblöcke) oder die Server-Konsole können das Panel verwalten."));
			return null;
		}
		return panel;
	}

	/**
	 * Player sources must be operators with the configured minimum level in the operator list itself (permission
	 * mods granting command access are not enough for panel access).
	 */
	private static boolean isAuthorizedPlayer(PanelRuntime panel, ServerPlayer player) {
		return panel.ops().isAuthorized(player.getUUID(), panel.minPermissionLevel());
	}

	private static boolean playerIdentityTrusted(PanelRuntime panel) {
		return panel.onlineMode() || panel.trustProxyForwardedIdentity();
	}

	private static Component link(String label, String url) {
		MutableComponent text = Component.literal(label).withStyle(ChatFormatting.AQUA, ChatFormatting.UNDERLINE);
		return text.withStyle(style -> style.withClickEvent(new ClickEvent.OpenUrl(URI.create(url)))
				.withHoverEvent(new HoverEvent.ShowText(Component.literal("Im Browser öffnen"))));
	}

	private static String who(CommandSourceStack source) {
		Caller caller = caller(source);
		return caller.isPlayer() ? caller.player().getGameProfile().name() : "console";
	}

	// ------------------------------------------------------------------ commands

	private int status(CommandContext<CommandSourceStack> ctx) {
		PanelRuntime panel = runtime.get();
		CommandSourceStack source = ctx.getSource();
		if (panel == null) {
			source.sendSystemMessage(Component.literal("MCASeServer: Panel nicht initialisiert."));
			return 0;
		}
		for (String line : panel.statusLines()) {
			source.sendSystemMessage(Component.literal(line));
		}
		return 1;
	}

	private int setup(CommandContext<CommandSourceStack> ctx, String targetName) {
		CommandSourceStack source = ctx.getSource();
		PanelRuntime panel = panel(source);
		if (panel == null) {
			return 0;
		}
		OpSnapshot.Op target;
		Caller caller = caller(source);
		if (targetName == null) {
			ServerPlayer player = caller.player();
			if (player == null) {
				source.sendFailure(Component.literal("Von der Konsole: /mcaseserver setup <spieler>"));
				return 0;
			}
			if (!playerIdentityTrusted(panel)) {
				source.sendFailure(Component.literal(
						"Server läuft im Offline-Modus: Zugang kann nur über die Server-Konsole eingerichtet werden."));
				return 0;
			}
			if (!isAuthorizedPlayer(panel, player)) {
				source.sendFailure(Component.literal("Nur Operatoren mit ausreichender Stufe können das Panel nutzen."));
				return 0;
			}
			target = panel.ops().get(player.getUUID());
		} else {
			if (!caller.console()) {
				source.sendFailure(Component.literal("Zugang für andere Spieler nur über die Server-Konsole."));
				return 0;
			}
			target = panel.ops().byName(targetName);
			if (target == null || target.level() < panel.minPermissionLevel()) {
				source.sendFailure(Component.literal(targetName + " ist kein Operator mit ausreichender Stufe."));
				return 0;
			}
		}
		String token = panel.auth().issueSetupToken(target.id(), who(source));
		String url = panel.baseUrl() + "/setup#t=" + token;
		Duration ttl = panel.auth().settings().setupTokenTtl();
		if (caller.isPlayer()) {
			source.sendSystemMessage(Component.literal("MCASeServer: Einmal-Link zum Setzen deines Passworts (gültig "
					+ ttl.toMinutes() + " Minuten): ").append(link("Passwort festlegen", url)));
		} else {
			source.sendSystemMessage(Component.literal("MCASeServer: Setup-Link für " + target.name() + " (gültig "
					+ ttl.toMinutes() + " Minuten, einmal verwendbar): " + url));
		}
		warnIfNoPublicUrl(source, panel);
		return 1;
	}

	private int login(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack source = ctx.getSource();
		PanelRuntime panel = panel(source);
		if (panel == null) {
			return 0;
		}
		ServerPlayer player = caller(source).player();
		if (player == null) {
			source.sendFailure(Component.literal("Nur im Spiel verfügbar."));
			return 0;
		}
		if (!panel.auth().settings().allowIngameTokenLogin() || !playerIdentityTrusted(panel)) {
			source.sendFailure(Component.literal("Einmal-Login ist deaktiviert."));
			return 0;
		}
		if (!isAuthorizedPlayer(panel, player)) {
			source.sendFailure(Component.literal("Nur Operatoren mit ausreichender Stufe können das Panel nutzen."));
			return 0;
		}
		String token = panel.auth().issueLoginToken(player.getUUID());
		String url = panel.baseUrl() + "/login#token=" + token;
		source.sendSystemMessage(Component.literal("MCASeServer: Einmal-Login (gültig "
				+ panel.auth().settings().loginTokenTtl().toSeconds() + " Sekunden): ").append(link("Panel öffnen", url)));
		warnIfNoPublicUrl(source, panel);
		return 1;
	}

	private int sessionsList(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack source = ctx.getSource();
		PanelRuntime panel = panel(source);
		if (panel == null) {
			return 0;
		}
		List<Session> sessions = panel.auth().sessions().list();
		source.sendSystemMessage(Component.literal("MCASeServer: " + sessions.size() + " aktive Session(s)"));
		Instant now = Instant.now();
		for (Session session : sessions) {
			OpSnapshot.Op op = panel.ops().get(session.account());
			source.sendSystemMessage(Component.literal(" - " + (op == null ? session.account() : op.name()) + " von "
					+ session.clientIp() + ", seit " + Duration.between(session.created(), now).toMinutes() + " min, "
					+ session.method().name().toLowerCase(java.util.Locale.ROOT)));
		}
		return sessions.size();
	}

	private int revoke(CommandContext<CommandSourceStack> ctx, String name) {
		CommandSourceStack source = ctx.getSource();
		PanelRuntime panel = panel(source);
		if (panel == null) {
			return 0;
		}
		OpSnapshot.Op op = panel.ops().byName(name);
		java.util.UUID id = op != null ? op.id() : panel.knownAccountByName(name);
		if (id == null) {
			source.sendFailure(Component.literal("Unbekannter Spieler: " + name));
			return 0;
		}
		int count = panel.auth().revokeSessions(id, who(source));
		source.sendSystemMessage(Component.literal("MCASeServer: " + count + " Session(s) von " + name + " beendet."));
		return count;
	}

	private int revokeAll(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack source = ctx.getSource();
		PanelRuntime panel = panel(source);
		if (panel == null) {
			return 0;
		}
		int count = panel.auth().revokeAllSessions(who(source));
		source.sendSystemMessage(Component.literal("MCASeServer: alle " + count + " Session(s) beendet."));
		return count;
	}

	private int totpReset(CommandContext<CommandSourceStack> ctx, String name) {
		return accountAction(ctx, name, (auth, id, by) -> auth.resetTotp(id, by), "TOTP zurückgesetzt");
	}

	private int accountRemove(CommandContext<CommandSourceStack> ctx, String name) {
		return accountAction(ctx, name, (auth, id, by) -> auth.removeAccount(id, by), "Zugang entfernt");
	}

	@FunctionalInterface
	private interface AccountAction {
		boolean apply(AuthService auth, java.util.UUID id, String by) throws IOException;
	}

	private int accountAction(CommandContext<CommandSourceStack> ctx, String name, AccountAction action, String done) {
		CommandSourceStack source = ctx.getSource();
		PanelRuntime panel = panel(source);
		if (panel == null) {
			return 0;
		}
		OpSnapshot.Op op = panel.ops().byName(name);
		java.util.UUID id = op != null ? op.id() : panel.knownAccountByName(name);
		if (id == null) {
			source.sendFailure(Component.literal("Unbekannter Spieler: " + name));
			return 0;
		}
		try {
			boolean changed = action.apply(panel.auth(), id, who(source));
			source.sendSystemMessage(Component.literal("MCASeServer: " + (changed ? done : "kein Zugang vorhanden")
					+ " für " + name + "."));
			return changed ? 1 : 0;
		} catch (IOException e) {
			LOGGER.error("MCASeServer: account update failed", e);
			source.sendFailure(Component.literal("Speichern fehlgeschlagen, siehe Server-Log."));
			return 0;
		}
	}

	private int reloadTls(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack source = ctx.getSource();
		PanelRuntime panel = panel(source);
		if (panel == null) {
			return 0;
		}
		String result = panel.reloadTls();
		source.sendSystemMessage(Component.literal("MCASeServer: " + result));
		return 1;
	}

	private static void warnIfNoPublicUrl(CommandSourceStack source, PanelRuntime panel) {
		if (!panel.hasPublicBaseUrl()) {
			source.sendSystemMessage(Component.literal(
					"Hinweis: network.publicBaseUrl ist nicht gesetzt; der Link funktioniert nur auf dem Server selbst.")
					.withStyle(ChatFormatting.YELLOW));
		}
	}
}
