package dev.terravista.model;

import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import org.jetbrains.annotations.Nullable;

/** 在按面选择的虚拟采样环境中生成流体几何。 */
final class FluidGeometryCapture {
    private final QuadVertexCapture opaque;
    private final QuadVertexCapture translucent;
    private final FluidRenderer renderer;
    FluidGeometryCapture(QuadVertexCapture opaque, QuadVertexCapture translucent) {
        this.opaque = opaque;
        this.translucent = translucent;
        renderer = new FluidRenderer(Minecraft.getInstance().getModelManager().getFluidStateModelSet());
    }
    void collect(BlockState state, int face) {
        try {
            renderer.tesselate(new SampleWorld(state, face), BlockPos.ZERO,
                    (layer, x, y, z, quad, tintColor, brightness, lightCoords) -> {
                        QuadVertexCapture target;
                        if (layer == ChunkSectionLayer.TRANSLUCENT) {
                            target = translucent;
                        } else {
                            var stream = opaque.vertices();
                            if (layer == ChunkSectionLayer.CUTOUT) stream.defaultMetadata(stream.defaultMetadata() | 1);
                            else stream.defaultMetadata(stream.defaultMetadata() & ~1);
                            target = opaque;
                        }
                        emitFluidQuad(target, quad);
                    }, state, state.getFluidState());
        } finally {
            translucent.vertices().defaultMetadata(0);
            opaque.vertices().defaultMetadata(0);
        }
    }
    static void emitFluidQuad(QuadVertexCapture target, BakedQuad quad) {
        for (int i = 0; i < 4; i++) {
            var p = quad.position(i);
            long uv = quad.packedUV(i);
            target.addVertex(p.x(), p.y(), p.z())
                    .setUv(UVPair.unpackU(uv), UVPair.unpackV(uv));
        }
    }
    private static boolean air(BlockPos position, int face) {
        var normal = Direction.from3DDataValue(face).getUnitVec3i();
        int dot = normal.getX() * position.getX() + normal.getY() * position.getY() + normal.getZ() * position.getZ();
        return dot >= 1;
    }
    private final class SampleWorld implements BlockAndTintGetter {
        private final BlockState state;
        private final int face;
        private SampleWorld(BlockState state, int face) { this.state = state; this.face = face; }
        // 以固定光照、高度和空方块实体提供流体采样环境。
        @Override public LevelLightEngine getLightEngine() { return LevelLightEngine.EMPTY; }
        @Override public int getBrightness(LightLayer type, BlockPos position) { return 0; }
        @Override public CardinalLighting cardinalLighting() { return CardinalLighting.DEFAULT; }
        @Override public int getBlockTint(BlockPos position, ColorResolver resolver) {
            var trans = translucent.vertices();
            var solid = opaque.vertices();
            trans.defaultMetadata(trans.defaultMetadata() | 4);
            solid.defaultMetadata(solid.defaultMetadata() | 4);
            return -1;
        }
        @Override public @Nullable BlockEntity getBlockEntity(BlockPos position) { return null; }
        @Override public BlockState getBlockState(BlockPos position) {
            if (air(position, face)) return Blocks.AIR.defaultBlockState();
            return state;
        }
        @Override public FluidState getFluidState(BlockPos position) {
            if (air(position, face)) return Blocks.AIR.defaultBlockState().getFluidState();
            return state.getFluidState();
        }
        @Override public int getHeight() { return 0; }
        @Override public int getMinY() { return 0; }
    }
}
