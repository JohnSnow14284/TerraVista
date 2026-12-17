package dev.terravista.render.gpu;

import dev.terravista.bootstrap.ModLog;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkEventCreateInfo;
import static dev.terravista.render.gpu.VulkanCalls.check;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/** 通过事件确认帧完成并回收资源，兼容尚未提交的借用帧与空闲停绘排空。 */
public final class FrameRetirement {
    public interface Listener { void retired(long inclusiveFrame); }
    private record Flight(long frame, long event) {}
    private record Resource(long frame, long buffer, long image, long view, long memory) {}
    private record Pipeline(long frame, long pipeline, long layout) {}

    private final VulkanDevice device;
    private long current;
    private long retired = -1;
    private boolean recording;
    private long minPendingFrame = Long.MAX_VALUE;
    private long maxPendingFrame = Long.MIN_VALUE;
    private final Deque<Flight> flights = new ArrayDeque<>();
    private final ArrayList<Long> events = new ArrayList<>();
    private final ArrayList<Resource> resources = new ArrayList<>();
    private final ArrayList<Pipeline> pipelines = new ArrayList<>();
    private final ArrayList<Listener> listeners = new ArrayList<>();

    FrameRetirement(VulkanDevice device) { this.device = device; }
    public long currentFrame() { return current; }
    public long retiredFrame() { return retired; }
    public int pendingCount() { return resources.size() + pipelines.size(); }
    public void addListener(Listener listener) { listeners.add(listener); }

    void setRecording(boolean active) {
        recording = active;
    }

    void stamp(VkCommandBuffer command) {
        long event = obtainEvent();
        vkCmdSetEvent(command, event, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT);
        flights.add(new Flight(current, event));
        current++;
    }

    public void poll() {
        boolean advanced = false;
        while (!flights.isEmpty()) {
            var frame = flights.peek();
            int status = vkGetEventStatus(device.device, frame.event);
            if (status == VK_EVENT_RESET) break;
            if (status != VK_EVENT_SET) check(status, "vkGetEventStatus");
            flights.pop();
            check(vkResetEvent(device.device, frame.event), "vkResetEvent");
            events.add(frame.event);
            if (frame.frame > retired) {
                retired = frame.frame;
                advanced = true;
            }
        }
        if (flights.isEmpty() && !recording && maxPendingFrame > retired) {
            if (retired < current) {
                retired = current;
                current++;
                advanced = true;
            }
        }
        if (advanced) {
            notifyListeners();
        }
        if (minPendingFrame <= retired) {
            destroyEligible();
        }
    }

    boolean hasFlights() { return !flights.isEmpty(); }
    void retireIdle() {
        if (recording || !flights.isEmpty()) return;
        if (retired < current) {
            retired = current;
            current++;
            notifyListeners();
        }
        if (minPendingFrame <= retired) {
            destroyEligible();
        }
    }

    private void notifyListeners() {
        for (var listener : listeners) listener.retired(retired);
    }

    private void destroyEligible() {
        resources.removeIf(resource -> {
            if (resource.frame <= retired) {
                if (resource.buffer != VK_NULL_HANDLE) vkDestroyBuffer(device.device, resource.buffer, null);
                if (resource.view != VK_NULL_HANDLE) vkDestroyImageView(device.device, resource.view, null);
                if (resource.image != VK_NULL_HANDLE) vkDestroyImage(device.device, resource.image, null);
                if (resource.memory != VK_NULL_HANDLE) vkFreeMemory(device.device, resource.memory, null);
                return true;
            }
            return false;
        });
        var iterator = pipelines.iterator();
        while (iterator.hasNext()) {
            var pipeline = iterator.next();
            if (pipeline.frame <= retired) {
                vkDestroyPipeline(device.device, pipeline.pipeline, null);
                vkDestroyPipelineLayout(device.device, pipeline.layout, null);
                iterator.remove();
            }
        }
        recomputePendingBounds();
    }

    private void recomputePendingBounds() {
        long min = Long.MAX_VALUE;
        long max = Long.MIN_VALUE;
        for (var resource : resources) {
            if (resource.frame < min) min = resource.frame;
            if (resource.frame > max) max = resource.frame;
        }
        for (var pipeline : pipelines) {
            if (pipeline.frame < min) min = pipeline.frame;
            if (pipeline.frame > max) max = pipeline.frame;
        }
        minPendingFrame = min;
        maxPendingFrame = max;
    }

    private void trackPending(long frame) {
        if (frame < minPendingFrame) minPendingFrame = frame;
        if (frame > maxPendingFrame) maxPendingFrame = frame;
    }

    private long obtainEvent() {
        if (!events.isEmpty()) return events.remove(events.size() - 1);
        try (var stack = stackPush()) {
            var create = VkEventCreateInfo.calloc(stack).sType$Default();
            var handle = stack.mallocLong(1);
            check(vkCreateEvent(device.device, create, null, handle), "vkCreateEvent");
            return handle.get(0);
        }
    }

    public void deferBuffer(long buffer, long memory) {
        trackPending(current);
        resources.add(new Resource(current, buffer, VK_NULL_HANDLE, VK_NULL_HANDLE, memory));
    }
    public void deferImage(long image, long view, long memory) {
        deferImage(current, image, view, memory);
    }
    public void deferImage(long frame, long image, long view, long memory) {
        trackPending(frame);
        resources.add(new Resource(frame, VK_NULL_HANDLE, image, view, memory));
    }
    public void deferPipeline(long pipeline, long layout) {
        trackPending(current);
        pipelines.add(new Pipeline(current, pipeline, layout));
    }

    void closePool() {
        for (long event : events) vkDestroyEvent(device.device, event, null);
        events.clear();
        int pending = pendingCount();
        if (pending != 0) ModLog.warn("Render: FrameCommands freed with " + pending + " pending destroys remaining");
    }
}
