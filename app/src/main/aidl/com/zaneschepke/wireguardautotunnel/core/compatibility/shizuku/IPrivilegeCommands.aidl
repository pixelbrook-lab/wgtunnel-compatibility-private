package com.zaneschepke.wireguardautotunnel.core.compatibility.shizuku;
interface IPrivilegeCommands {
    String execute(String command) = 0;
    void destroy() = 16777114;
}
