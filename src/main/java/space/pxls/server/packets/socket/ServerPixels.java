package space.pxls.server.packets.socket;

public class ServerPixels {
    public String type = "pixels";
    public Integer count;
    public String cause;
    // Seconds until the next stacked pixel (estimate: the cooldown follows the online count). Null when the stack is full.
    public Integer nextStackIn;

    public ServerPixels(Integer count, String cause) {
        this(count, cause, null);
    }

    public ServerPixels(Integer count, String cause, Integer nextStackIn) {
        this.count = count;
        this.cause = cause;
        this.nextStackIn = nextStackIn;
    }

    public String getType() {
        return type;
    }

    public Integer getCount() {
        return count;
    }

    public String getCause() {
        return cause;
    }

    public Integer getNextStackIn() {
        return nextStackIn;
    }
}
