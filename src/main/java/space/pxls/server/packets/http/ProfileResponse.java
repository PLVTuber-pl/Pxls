package space.pxls.server.packets.http;

import space.pxls.data.DBWarning;

import java.util.List;
import java.util.Map;

public record ProfileResponse(
    UserProfile user,
    UserProfileMinimal self,
    String palette,
    int newFactionMinPixels,
    int maxFactionTagLength,
    int maxFactionNameLength,
    List<ProfileReport> canvasReports,
    List<ProfileReport> chatReports,
    List<DBWarning.PlayerView> warnings,
    boolean snipMode,
    Map<String, String> keys
) {}
