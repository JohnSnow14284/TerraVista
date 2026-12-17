package dev.terravista.compat.iris;

/** 为 Iris ProgramSet 提供 Voxy 协议解析结果与目录路径访问。 */
public interface ProgramSetPatchAccess {
    VoxyPatchSpec.ParseResult terravista$voxyPatch();

    String terravista$packDirectory();
}
