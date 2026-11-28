package de.mcaseserver.fabric.mixin;

import de.mcaseserver.fabric.OpHooks;
import de.mcaseserver.fabric.maintenance.MaintenanceController;
import java.net.SocketAddress;
import net.minecraft.network.chat.Component;
import java.util.Optional;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Signals operator changes made through {@code /op} and {@code /deop} so panel sessions are revoked immediately. */
@Mixin(PlayerList.class)
// Injector methods are invoked by Mixin, not by Java code.
@SuppressWarnings({"UnusedMethod", "UnusedVariable"})
abstract class PlayerListMixin {

	@Inject(method = "op(Lnet/minecraft/server/players/NameAndId;Ljava/util/Optional;Ljava/util/Optional;)V",
			at = @At("TAIL"))
	private void mcaseserver$afterOp(NameAndId nameAndId, Optional<LevelBasedPermissionSet> permissions,
			Optional<Boolean> canBypassPlayerLimit, CallbackInfo ci) {
		OpHooks.changed();
	}

	/** No logins while a world write holds the server in maintenance. */
	@Inject(method = "canPlayerLogin", at = @At("HEAD"), cancellable = true)
	private void mcaseserver$blockLoginDuringMaintenance(SocketAddress address, NameAndId nameAndId,
			CallbackInfoReturnable<Component> cir) {
		if (MaintenanceController.active()) {
			cir.setReturnValue(MaintenanceController.kickMessage());
		}
	}

	@Inject(method = "deop", at = @At("TAIL"))
	private void mcaseserver$afterDeop(NameAndId nameAndId, CallbackInfo ci) {
		OpHooks.changed();
	}
}
