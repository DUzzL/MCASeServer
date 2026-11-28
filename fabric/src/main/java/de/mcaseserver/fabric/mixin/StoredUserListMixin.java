package de.mcaseserver.fabric.mixin;

import de.mcaseserver.fabric.OpHooks;
import net.minecraft.server.players.ServerOpList;
import net.minecraft.server.players.StoredUserList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Signals every mutation of the operator list, including reloads of {@code ops.json} ({@code load()} writes the
 * internal map directly and bypasses {@code add}). Other user lists (bans, whitelist) are ignored.
 */
@Mixin(StoredUserList.class)
// Injector methods are invoked by Mixin, not by Java code.
@SuppressWarnings({"UnusedMethod", "UnusedVariable"})
abstract class StoredUserListMixin {

	private boolean mcaseserver$isOpList() {
		return (Object) this instanceof ServerOpList;
	}

	@Inject(method = "add", at = @At("TAIL"))
	private void mcaseserver$afterAdd(CallbackInfoReturnable<Boolean> cir) {
		if (mcaseserver$isOpList()) {
			OpHooks.changed();
		}
	}

	@Inject(method = "remove(Ljava/lang/Object;)Z", at = @At("TAIL"))
	private void mcaseserver$afterRemove(CallbackInfoReturnable<Boolean> cir) {
		if (mcaseserver$isOpList()) {
			OpHooks.changed();
		}
	}

	@Inject(method = "remove(Lnet/minecraft/server/players/StoredUserEntry;)Z", at = @At("TAIL"))
	private void mcaseserver$afterRemoveEntry(CallbackInfoReturnable<Boolean> cir) {
		if (mcaseserver$isOpList()) {
			OpHooks.changed();
		}
	}

	@Inject(method = "clear", at = @At("TAIL"))
	private void mcaseserver$afterClear(CallbackInfo ci) {
		if (mcaseserver$isOpList()) {
			OpHooks.changed();
		}
	}

	@Inject(method = "load", at = @At("TAIL"))
	private void mcaseserver$afterLoad(CallbackInfo ci) {
		if (mcaseserver$isOpList()) {
			OpHooks.changed();
		}
	}
}
