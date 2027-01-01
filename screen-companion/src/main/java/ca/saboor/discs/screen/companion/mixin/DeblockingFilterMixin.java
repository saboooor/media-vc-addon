package ca.saboor.discs.screen.companion.mixin;

import ca.saboor.discs.screen.companion.VideoDecoderThread;
import org.jcodec.codecs.h264.decode.DeblockerInput;
import org.jcodec.codecs.h264.decode.deblock.DeblockingFilter;
import org.jcodec.common.model.Picture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = DeblockingFilter.class, remap = false)
abstract class DeblockingFilterMixin {
    @Shadow private DeblockerInput di;

    // JCodec 0.2.5 runs its full deblocking pass even when every slice opts out.
    @Inject(method = "deblockFrame", at = @At("HEAD"), cancellable = true)
    private void vcb$honorDisabledFilter(Picture picture, CallbackInfo ci) {
        if (VideoDecoderThread.skipDeblocking(di.shs)) ci.cancel();
    }
}
