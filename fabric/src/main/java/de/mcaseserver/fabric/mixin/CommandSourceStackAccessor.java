package de.mcaseserver.fabric.mixin;

import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes the output target of a command source. {@code execute as <player>} changes the source entity but keeps the
 * original output, so the output is what identifies who actually receives a command's feedback.
 */
@Mixin(CommandSourceStack.class)
public interface CommandSourceStackAccessor {
	@Accessor("source")
	CommandSource mcaseserver$output();
}
