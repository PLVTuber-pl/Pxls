package space.pxls.user;

import space.pxls.server.packets.http.UserProfileMinimal;

import java.util.List;

public record ProfileFaction(
        int id,
        String name,
        String tag,
        int color,
        int ownerId,
        String ownerName,
        String canvasCode,
        long created,
        List<UserProfileMinimal> members,
        List<UserProfileMinimal> bans,
        // PLVTuber: the viewer's role (owner/officer/member), the officers' ids and, for the
        // owner and officers, the pending join requests
        String myRole,
        List<Integer> officers,
        List<FactionRoster.Request> requests
) {}
