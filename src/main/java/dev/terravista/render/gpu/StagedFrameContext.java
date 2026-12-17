package dev.terravista.render.gpu;

/** 跨 Iris 不透明与半透明两个阶段共享的帧上下文与生命周期守卫。 */
public final class StagedFrameContext {
    public enum Phase {
        IDLE,
        BEGUN,
        OPAQUE_OBSERVED,
        OPAQUE_RECORDED,
        TRANSLUCENT_OBSERVED,
        TRANSLUCENT_RECORDED,
        FINISHED,
        CANCELLED
    }

    private long hostGeneration = -1L;
    private long frameIndex = -1L;
    private String dimension = "";
    private int width;
    private int height;
    private Phase phase = Phase.IDLE;

    public long hostGeneration() { return hostGeneration; }
    public long frameIndex() { return frameIndex; }
    public String dimension() { return dimension; }
    public int width() { return width; }
    public int height() { return height; }
    public Phase phase() { return phase; }

    public boolean isOpen() {
        return phase == Phase.BEGUN
                || phase == Phase.OPAQUE_OBSERVED
                || phase == Phase.OPAQUE_RECORDED
                || phase == Phase.TRANSLUCENT_OBSERVED
                || phase == Phase.TRANSLUCENT_RECORDED;
    }

    public void begin(long hostGeneration, long frameIndex, String dimension, int width, int height) {
        if (isOpen()) {
            throw new IllegalStateException("Cannot begin staged frame while previous frame is in phase " + phase);
        }
        this.hostGeneration = hostGeneration;
        this.frameIndex = frameIndex;
        this.dimension = dimension == null ? "" : dimension;
        this.width = width;
        this.height = height;
        this.phase = Phase.BEGUN;
    }

    public void markOpaqueObserved(long expectedGeneration) {
        verifyGeneration("opaque observe", expectedGeneration);
        if (phase != Phase.BEGUN) {
            throw new IllegalStateException("Expected BEGUN before opaque observe, got " + phase);
        }
        phase = Phase.OPAQUE_OBSERVED;
    }

    public void markOpaqueRecorded(long expectedGeneration) {
        verifyGeneration("opaque stage", expectedGeneration);
        if (phase != Phase.BEGUN) {
            throw new IllegalStateException("Expected BEGUN before opaque stage, got " + phase);
        }
        phase = Phase.OPAQUE_RECORDED;
    }

    public void markTranslucentObserved(long expectedGeneration) {
        verifyGeneration("translucent observe", expectedGeneration);
        if (phase != Phase.OPAQUE_OBSERVED && phase != Phase.OPAQUE_RECORDED) {
            throw new IllegalStateException("Expected OPAQUE_OBSERVED/RECORDED before translucent observe, got " + phase);
        }
        phase = Phase.TRANSLUCENT_OBSERVED;
    }

    public void markTranslucentRecorded(long expectedGeneration) {
        verifyGeneration("translucent stage", expectedGeneration);
        if (phase != Phase.OPAQUE_RECORDED) {
            throw new IllegalStateException("Expected OPAQUE_RECORDED before translucent stage, got " + phase);
        }
        phase = Phase.TRANSLUCENT_RECORDED;
    }

    public void finish(long expectedGeneration) {
        verifyGeneration("finish", expectedGeneration);
        if (phase != Phase.OPAQUE_OBSERVED
                && phase != Phase.OPAQUE_RECORDED
                && phase != Phase.TRANSLUCENT_OBSERVED
                && phase != Phase.TRANSLUCENT_RECORDED) {
            throw new IllegalStateException("Cannot finish staged frame from phase " + phase);
        }
        phase = Phase.FINISHED;
    }

    private void verifyGeneration(String stage, long expectedGeneration) {
        if (hostGeneration != expectedGeneration) {
            throw new IllegalStateException("Generation mismatch on " + stage + ": " + expectedGeneration + " != " + hostGeneration);
        }
    }

    public void cancel() {
        phase = Phase.CANCELLED;
    }
}
