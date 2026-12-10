package space.pxls.server.packets.http;

public record ProfileReport(
        Integer id,
        Integer x,
        Integer y,
        Integer chatMessageId,
        String target,
        long time,
        String message,
        boolean closed,
        // PLVTuber: the answer staff gave (outcome null when closed without one, e.g. before
        // answers existed), and when.
        String outcome,
        String reply,
        Integer closedAt
) {}
