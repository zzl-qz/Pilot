/*
 * Windows 写入受限令牌运行器。只在 Windows 上编译。
 *
 * 探测：pilot-sandbox.exe --probe
 *   只创建令牌。成功退出 0，任一步 Win32 失败则退出该错误码，不启动命令。
 *
 * 执行：pilot-sandbox.exe --workspace DIR [--temp DIR] [--write DIR]... -- command args...
 *   令牌标志：DISABLE_MAX_PRIVILEGE | LUA_TOKEN | WRITE_RESTRICTED，限制 SID 只有一个
 *   由工作区路径派生的能力 SID。写访问检查只看这个 SID：授权过的目录（工作区、私有临时目录、
 *   构建缓存）可写，其余位置一律拒绝；读盘和网络不走这一层，仍是系统原样权限。
 *
 *   授权用继承 ACE：新建的文件和子目录自动可写。已存在的条目在首次授权时逐个补 ACE。
 *   能力 SID 由工作区路径稳定派生，目录里已经带上这个 SID 就跳过整棵子树，不在每次启动时重复遍历。
 *
 * Java 侧见 OsSandbox.windows。运行器缺失或 --probe 非 0 时，Java 不启动命令。
 */
#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <aclapi.h>
#include <sddl.h>
#include <shellapi.h>
#include <stdio.h>
#include <string.h>
#include <wchar.h>

/* 路径缓冲够用即可：单帧占几百字节时，深目录递归才不会把栈吃穿。 */
#define PILOT_PATH_CHARS 1024
#define PILOT_MAX_WRITES 128
#define PILOT_MAX_DENIES 128
#define PILOT_MAX_COMMAND 32768
#define PILOT_LOCK_BFS_CAP 2048
#define PILOT_LOCK_MAX_ENTRIES 2000
#define PILOT_LOCK_BUDGET_MS 1200u
#define PILOT_LOCK_PREPARE_BUDGET_MS 2500u
/* runner 自身的失败（不是命令失败、也不是被沙箱拒绝）：Java 侧按这个退出码判「沙箱坏了」。 */
#define PILOT_RUNNER_FAILURE 127

static int fail(DWORD code) {
    return code == 0 ? 1 : (int) code;
}

/* FNV-1a 逐字符混入，把一个路径摊成四个 31 位子授权值。 */
static DWORD mix(const wchar_t *text, DWORD seed) {
    DWORD hash = 2166136261u ^ seed;
    for (const wchar_t *cursor = text; *cursor != 0; ++cursor) {
        hash = (hash ^ (DWORD)(*cursor & 0xFF)) * 16777619u;
        hash = (hash ^ (DWORD)((*cursor >> 8) & 0xFF)) * 16777619u;
    }
    return hash & 0x7FFFFFFF;
}

/* 同一个工作区每次都得到同一个能力 SID，授权结果可以跨启动复用。 */
static PSID capability_sid(const wchar_t *workspace) {
    SID_IDENTIFIER_AUTHORITY authority = {SECURITY_NT_AUTHORITY};
    PSID sid = NULL;
    if (!AllocateAndInitializeSid(&authority, 5, mix(workspace, 0), mix(workspace, 1), mix(workspace, 2),
            mix(workspace, 3), 0x504C54, 0, 0, 0, &sid)) {
        return NULL;
    }
    return sid;
}

/* 取一个 well-known SID（Everyone / Low 完整性标签）；失败返回 NULL。 */
static PSID well_known_sid(WELL_KNOWN_SID_TYPE type) {
    DWORD length = SECURITY_MAX_SID_SIZE;
    PSID sid = LocalAlloc(LPTR, length);
    if (sid == NULL) {
        return NULL;
    }
    if (!CreateWellKnownSid(type, NULL, sid, &length)) {
        LocalFree(sid);
        return NULL;
    }
    return sid;
}

/* 登录会话 SID（S-1-5-5-x-y）：受限令牌缺它时早启动阶段会 0xC0000142。 */
static PSID logon_sid(HANDLE token) {
    DWORD needed = 0;
    GetTokenInformation(token, TokenGroups, NULL, 0, &needed);
    if (needed == 0) {
        return NULL;
    }
    TOKEN_GROUPS *groups = HeapAlloc(GetProcessHeap(), 0, needed);
    if (groups == NULL) {
        return NULL;
    }
    PSID copy = NULL;
    if (GetTokenInformation(token, TokenGroups, groups, needed, &needed)) {
        for (DWORD index = 0; index < groups->GroupCount; ++index) {
            if ((groups->Groups[index].Attributes & SE_GROUP_LOGON_ID) != SE_GROUP_LOGON_ID) {
                continue;
            }
            DWORD length = GetLengthSid(groups->Groups[index].Sid);
            copy = LocalAlloc(LPTR, length);
            if (copy != NULL && !CopySid(length, copy, groups->Groups[index].Sid)) {
                LocalFree(copy);
                copy = NULL;
            }
            break;
        }
    }
    HeapFree(GetProcessHeap(), 0, groups);
    return copy;
}

static PSID current_logon_sid(void) {
    HANDLE token = NULL;
    PSID copy = NULL;
    if (!OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &token)) {
        return NULL;
    }
    copy = logon_sid(token);
    CloseHandle(token);
    return copy;
}

/* 当前进程用户 SID；ACL 修复用它补完全控制。 */
static PSID current_user_sid(void) {
    HANDLE token = NULL;
    if (!OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &token)) {
        return NULL;
    }
    DWORD needed = 0;
    GetTokenInformation(token, TokenUser, NULL, 0, &needed);
    TOKEN_USER *user = needed == 0 ? NULL : HeapAlloc(GetProcessHeap(), 0, needed);
    PSID copy = NULL;
    if (user != NULL && GetTokenInformation(token, TokenUser, user, needed, &needed)) {
        DWORD length = GetLengthSid(user->User.Sid);
        copy = LocalAlloc(LPTR, length);
        if (copy != NULL && !CopySid(length, copy, user->User.Sid)) {
            LocalFree(copy);
            copy = NULL;
        }
    }
    if (user != NULL) {
        HeapFree(GetProcessHeap(), 0, user);
    }
    CloseHandle(token);
    return copy;
}

/*
 * 限制 SID 列表 = [登录 SID, Everyone, 工作区能力 SID]。
 *
 * 只放能力 SID 时：早启动 DLL 初始化拿不到桌面/设备对象（0xC0000142），git/node 打开 NUL 也被
 * 第二次写检查拒绝。Everyone 带来的宽泛写权限由「令牌降 Low + 授权目录 Low 标签」压回去：
 * 没打标签的对象一律 no-write-up，所以 Everyone 授权不会变成实际可写。
 */
static HANDLE restricted_token(PSID capability, PSID cache, PSID logon, PSID world) {
    HANDLE current = NULL;
    HANDLE restricted = NULL;
    SID_AND_ATTRIBUTES sids[4];
    sids[0].Sid = logon;
    sids[0].Attributes = 0;
    sids[1].Sid = world;
    sids[1].Attributes = 0;
    sids[2].Sid = capability;
    sids[2].Attributes = 0;
    sids[3].Sid = cache;
    sids[3].Attributes = 0;
    if (!OpenProcessToken(GetCurrentProcess(),
            TOKEN_DUPLICATE | TOKEN_QUERY | TOKEN_ASSIGN_PRIMARY | TOKEN_ADJUST_DEFAULT, &current)) {
        return NULL;
    }
    if (!CreateRestrictedToken(current, DISABLE_MAX_PRIVILEGE | WRITE_RESTRICTED, 0, NULL, 0, NULL, 4, sids,
            &restricted)) {
        restricted = NULL;
    }
    CloseHandle(current);
    return restricted;
}

/* 令牌降到 Low 完整性；不降的话 Low 标签对它不起作用。 */
static BOOL lower_integrity(HANDLE token, PSID low) {
    DWORD sidLength = GetLengthSid(low);
    DWORD length = sizeof(SID_AND_ATTRIBUTES) + sidLength;
    BYTE *buffer = LocalAlloc(LPTR, length);
    if (buffer == NULL) {
        return FALSE;
    }
    SID_AND_ATTRIBUTES *label = (SID_AND_ATTRIBUTES *)buffer;
    label->Sid = low;
    label->Attributes = SE_GROUP_INTEGRITY;
    CopyMemory(buffer + sizeof(SID_AND_ATTRIBUTES), low, sidLength);
    BOOL ok = SetTokenInformation(token, TokenIntegrityLevel, buffer, length) != 0;
    LocalFree(buffer);
    return ok;
}

/*
 * 默认 DACL 里没有限制 SID 时，子进程新建匿名管道会过不了第二次写检查（spawn EPERM）。
 * 把限制 SID 的完全控制 ACE 合并进默认 DACL。
 */
static BOOL extend_default_dacl(HANDLE token, PSID sid) {
    DWORD needed = 0;
    GetTokenInformation(token, TokenDefaultDacl, NULL, 0, &needed);
    if (needed == 0) {
        return FALSE;
    }
    TOKEN_DEFAULT_DACL *info = HeapAlloc(GetProcessHeap(), 0, needed);
    if (info == NULL) {
        return FALSE;
    }
    BOOL ok = FALSE;
    if (GetTokenInformation(token, TokenDefaultDacl, info, needed, &needed)) {
        EXPLICIT_ACCESSW request;
        ZeroMemory(&request, sizeof(request));
        request.grfAccessPermissions = FILE_ALL_ACCESS;
        request.grfAccessMode = GRANT_ACCESS;
        request.grfInheritance = NO_INHERITANCE;
        request.Trustee.TrusteeForm = TRUSTEE_IS_SID;
        request.Trustee.TrusteeType = TRUSTEE_IS_UNKNOWN;
        request.Trustee.ptstrName = (LPWSTR)sid;
        PACL updated = NULL;
        if (SetEntriesInAclW(1, &request, info->DefaultDacl, &updated) == ERROR_SUCCESS) {
            TOKEN_DEFAULT_DACL merged;
            merged.DefaultDacl = updated;
            ok = SetTokenInformation(token, TokenDefaultDacl, &merged, sizeof(merged)) != 0;
            LocalFree(updated);
        }
    }
    HeapFree(GetProcessHeap(), 0, info);
    return ok;
}

static BOOL acl_has(PACL dacl, PSID sid, BOOL deny) {
    BYTE type = deny ? ACCESS_DENIED_ACE_TYPE : ACCESS_ALLOWED_ACE_TYPE;
    if (dacl == NULL) {
        return FALSE;
    }
    for (WORD index = 0; index < dacl->AceCount; ++index) {
        LPVOID entry = NULL;
        if (!GetAce(dacl, index, &entry)) {
            continue;
        }
        ACCESS_ALLOWED_ACE *ace = (ACCESS_ALLOWED_ACE *)entry;
        if (ace->Header.AceType == type && EqualSid((PSID)&ace->SidStart, sid)) {
            return TRUE;
        }
    }
    return FALSE;
}

/* 同一条 ACE 已经写进 DACL：启动时每次都要先看这一眼，已经在的条目不再重复写。 */
static BOOL acl_has_on_path(const wchar_t *path, PSID sid, BOOL deny) {
    BOOL present = FALSE;
    PACL dacl = NULL;
    PSECURITY_DESCRIPTOR descriptor = NULL;
    if (GetNamedSecurityInfoW((LPWSTR)path, SE_FILE_OBJECT, DACL_SECURITY_INFORMATION, NULL, NULL, &dacl, NULL,
            &descriptor) == ERROR_SUCCESS) {
        present = acl_has(dacl, sid, deny);
        LocalFree(descriptor);
    }
    return present;
}

/* 授权掩码：读写执行 + 删除（icacls 里显示的 Modify），不给 WRITE_DAC/WRITE_OWNER，子进程改不了自己的 ACL。 */
#define PILOT_GRANT_MASK 0x1301BFu

/* child 是否等于 parent 或在其之下（大小写不敏感，按目录边界比较）。 */
static BOOL path_inside(const wchar_t *child, const wchar_t *parent) {
    size_t parentLength = wcslen(parent);
    size_t childLength = wcslen(child);
    if (parentLength == 0 || childLength < parentLength || _wcsnicmp(child, parent, parentLength) != 0) {
        return FALSE;
    }
    if (childLength == parentLength) {
        return TRUE;
    }
    return child[parentLength] == L'\\' || parent[parentLength - 1] == L'\\';
}

static BOOL path_is_denied(const wchar_t *path, const wchar_t *const *denies, int deny_count) {
    if (denies == NULL || deny_count <= 0) {
        return FALSE;
    }
    for (int i = 0; i < deny_count; ++i) {
        if (denies[i] != NULL && path_inside(path, denies[i])) {
            return TRUE;
        }
    }
    return FALSE;
}

static BOOL has_strict_child_deny(const wchar_t *dir, const wchar_t *const *denies, int deny_count) {
    if (denies == NULL || deny_count <= 0) {
        return FALSE;
    }
    for (int i = 0; i < deny_count; ++i) {
        if (denies[i] != NULL && _wcsicmp(denies[i], dir) != 0 && path_inside(denies[i], dir)
            && GetFileAttributesW(denies[i]) != INVALID_FILE_ATTRIBUTES) {
            return TRUE;
        }
    }
    return FALSE;
}

/* SACL 里是否已经有 Low 标签。 */
static BOOL sacl_has(PACL sacl, PSID low) {
    if (sacl == NULL) {
        return FALSE;
    }
    for (WORD index = 0; index < sacl->AceCount; ++index) {
        LPVOID entry = NULL;
        if (!GetAce(sacl, index, &entry)) {
            continue;
        }
        SYSTEM_MANDATORY_LABEL_ACE *ace = (SYSTEM_MANDATORY_LABEL_ACE *)entry;
        if (ace->Header.AceType == SYSTEM_MANDATORY_LABEL_ACE_TYPE && EqualSid((PSID)&ace->SidStart, low)) {
            return TRUE;
        }
    }
    return FALSE;
}

/* 单条 Low 标签 ACL：目录带继承到子容器和对象，普通文件不带继承标志。 */
static BOOL build_low_label_acl(PSID low, BOOL directory, PACL *out) {
    DWORD sidLength = GetLengthSid(low);
    DWORD length = sizeof(ACL) + sizeof(SYSTEM_MANDATORY_LABEL_ACE) - sizeof(DWORD) + sidLength;
    PACL acl = LocalAlloc(LPTR, length);
    if (acl == NULL) {
        return FALSE;
    }
    DWORD flags = directory ? (OBJECT_INHERIT_ACE | CONTAINER_INHERIT_ACE) : 0;
    if (!InitializeAcl(acl, length, ACL_REVISION)
        || !AddMandatoryAce(acl, ACL_REVISION, flags, SYSTEM_MANDATORY_LABEL_NO_WRITE_UP, low)) {
        LocalFree(acl);
        return FALSE;
    }
    *out = acl;
    return TRUE;
}

/* 只写 Low 标签（不碰 DACL）：SACL 受保护的目录不继承父级标签，需要单独补。 */
static BOOL sacl_has_on_path(const wchar_t *path, PSID low) {
    BOOL present = FALSE;
    PACL sacl = NULL;
    PSECURITY_DESCRIPTOR descriptor = NULL;
    if (GetNamedSecurityInfoW((LPWSTR)path, SE_FILE_OBJECT, LABEL_SECURITY_INFORMATION, NULL, NULL, NULL, &sacl,
            &descriptor) == ERROR_SUCCESS) {
        present = sacl_has(sacl, low);
        LocalFree(descriptor);
    }
    return present;
}

/* 抽样检查根目录的非拒绝直属子项：若多数样本已就绪，只需刷新根目录本身，避免全树慢速重铺。 */
static BOOL children_sample_ready(const wchar_t *dir, PSID capability, PSID low, BOOL checkDacl, BOOL checkLow,
    const wchar_t *const *denies, int deny_count) {
    wchar_t pattern[PILOT_PATH_CHARS];
    if (wcslen(dir) + 3 >= PILOT_PATH_CHARS) {
        return FALSE;
    }
    wcscpy(pattern, dir);
    wcscat(pattern, L"\\*");
    WIN32_FIND_DATAW item;
    HANDLE find = FindFirstFileW(pattern, &item);
    if (find == INVALID_HANDLE_VALUE) {
        return FALSE;
    }
    int checked = 0;
    int readyCount = 0;
    do {
        if ((item.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0
            || wcscmp(item.cFileName, L".") == 0 || wcscmp(item.cFileName, L"..") == 0) {
            continue;
        }
        wchar_t child[PILOT_PATH_CHARS];
        if (wcslen(dir) + wcslen(item.cFileName) + 2 >= PILOT_PATH_CHARS) {
            continue;
        }
        wcscpy(child, dir);
        wcscat(child, L"\\");
        wcscat(child, item.cFileName);
        if (path_is_denied(child, denies, deny_count)) {
            continue;
        }
        if ((!checkDacl || acl_has_on_path(child, capability, FALSE))
            && (!checkLow || sacl_has_on_path(child, low))) {
            readyCount++;
        }
        if (++checked >= 24) {
            break;
        }
    } while (FindNextFileW(find, &item));
    FindClose(find);
    return checked > 0 && readyCount * 2 >= checked;
}

static BOOL set_root_dacl_only(const wchar_t *path, PACL dacl) {
    HANDLE handle = CreateFileW(path, WRITE_DAC, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, NULL,
        OPEN_EXISTING, FILE_FLAG_BACKUP_SEMANTICS, NULL);
    if (handle == INVALID_HANDLE_VALUE) {
        return FALSE;
    }
    SECURITY_DESCRIPTOR sd;
    BOOL ok = InitializeSecurityDescriptor(&sd, SECURITY_DESCRIPTOR_REVISION)
        && SetSecurityDescriptorDacl(&sd, TRUE, dacl, FALSE)
        && SetKernelObjectSecurity(handle, DACL_SECURITY_INFORMATION, &sd);
    CloseHandle(handle);
    return ok;
}

static BOOL set_root_label_only(const wchar_t *path, PACL labelAcl) {
    HANDLE handle = CreateFileW(path, WRITE_OWNER, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, NULL,
        OPEN_EXISTING, FILE_FLAG_BACKUP_SEMANTICS, NULL);
    if (handle == INVALID_HANDLE_VALUE) {
        return FALSE;
    }
    SECURITY_DESCRIPTOR sd;
    BOOL ok = InitializeSecurityDescriptor(&sd, SECURITY_DESCRIPTOR_REVISION)
        && SetSecurityDescriptorSacl(&sd, TRUE, labelAcl, FALSE)
        && SetKernelObjectSecurity(handle, LABEL_SECURITY_INFORMATION, &sd);
    CloseHandle(handle);
    return ok;
}

/*
 * 独立校验 DACL 与 Low 标签并按需补齐，避免只缺标签时误触发整棵目录树重铺 DACL。
 * 若目录含 --deny 子路径则只更新当前目录并逐个放行非拒绝子项；若直属子项样本已就绪，仅更新根目录对象安全描述符。
 */
static BOOL grant_write(const wchar_t *path, PSID capability, PSID low, PSID world, const wchar_t *const *denies,
    int deny_count) {
    DWORD attributes = GetFileAttributesW(path);
    if (attributes == INVALID_FILE_ATTRIBUTES) {
        return FALSE;
    }
    BOOL directory = (attributes & FILE_ATTRIBUTE_DIRECTORY) != 0;
    PACL dacl = NULL;
    PACL sacl = NULL;
    PSECURITY_DESCRIPTOR descriptor = NULL;
    if (GetNamedSecurityInfoW((LPWSTR)path, SE_FILE_OBJECT, DACL_SECURITY_INFORMATION | LABEL_SECURITY_INFORMATION,
            NULL, NULL, &dacl, &sacl, &descriptor) != ERROR_SUCCESS) {
        fprintf(stderr, "pilot-sandbox: read security failed (%lu) on %ls\n", (unsigned long)GetLastError(), path);
        return FALSE;
    }
    BOOL hasDacl = acl_has(dacl, capability, FALSE) && (!directory || acl_has(dacl, world, TRUE));
    BOOL hasLow = sacl_has(sacl, low);
    if (hasDacl && hasLow) {
        LocalFree(descriptor);
        return TRUE;
    }
    BOOL splitChildren = directory && has_strict_child_deny(path, denies, deny_count);
    BOOL sampleReadyDacl = FALSE;
    BOOL sampleReadyLow = FALSE;
    if (directory) {
        if (!hasDacl) {
            sampleReadyDacl = children_sample_ready(path, capability, low, TRUE, FALSE, denies, deny_count);
        }
        if (!hasLow) {
            sampleReadyLow = children_sample_ready(path, capability, low, FALSE, TRUE, denies, deny_count);
        }
    }
    BOOL needChildrenWalk = splitChildren && ((!hasDacl && !sampleReadyDacl) || (!hasLow && !sampleReadyLow));
    if (!hasDacl) {
        EXPLICIT_ACCESSW entries[2];
        ZeroMemory(entries, sizeof(entries));
        DWORD entryCount = 0;
        if (directory) {
            entries[0].grfAccessPermissions = FILE_DELETE_CHILD;
            entries[0].grfAccessMode = DENY_ACCESS;
            entries[0].grfInheritance = NO_INHERITANCE;
            entries[0].Trustee.TrusteeForm = TRUSTEE_IS_SID;
            entries[0].Trustee.TrusteeType = TRUSTEE_IS_UNKNOWN;
            entries[0].Trustee.ptstrName = (LPWSTR)world;
            entryCount = 1;
        }
        entries[entryCount].grfAccessPermissions = PILOT_GRANT_MASK;
        entries[entryCount].grfAccessMode = GRANT_ACCESS;
        entries[entryCount].grfInheritance = directory ? (OBJECT_INHERIT_ACE | CONTAINER_INHERIT_ACE) : NO_INHERITANCE;
        entries[entryCount].Trustee.TrusteeForm = TRUSTEE_IS_SID;
        entries[entryCount].Trustee.TrusteeType = TRUSTEE_IS_UNKNOWN;
        entries[entryCount].Trustee.ptstrName = (LPWSTR)capability;
        entryCount++;
        PACL updated = NULL;
        DWORD merge = SetEntriesInAclW(entryCount, entries, dacl, &updated);
        LocalFree(descriptor);
        descriptor = NULL;
        if (merge != ERROR_SUCCESS) {
            fprintf(stderr, "pilot-sandbox: merge security failed (%lu) on %ls\n", (unsigned long)merge, path);
            return FALSE;
        }
        BOOL daclApplied = (!directory || splitChildren || sampleReadyDacl) && set_root_dacl_only(path, updated);
        if (!daclApplied && splitChildren) {
            LocalFree(updated);
            fprintf(stderr, "pilot-sandbox: set root dacl failed (%lu) on %ls\n", (unsigned long)GetLastError(), path);
            return FALSE;
        }
        if (!daclApplied) {
            DWORD applied = SetNamedSecurityInfoW((LPWSTR)path, SE_FILE_OBJECT, DACL_SECURITY_INFORMATION, NULL, NULL,
                updated, NULL);
            if (applied != ERROR_SUCCESS) {
                LocalFree(updated);
                fprintf(stderr, "pilot-sandbox: set dacl failed (%lu) on %ls\n", (unsigned long)applied, path);
                return FALSE;
            }
        }
        LocalFree(updated);
    } else {
        LocalFree(descriptor);
        descriptor = NULL;
    }
    if (!hasLow) {
        // 标签单独写：DACL+LABEL 合在一次调用里会要求 SE_SECURITY_NAME，普通用户目录上直接被拒（5）；
        // 只写 LABEL 时只要 WRITE_OWNER，和 icacls /setintegritylevel 的权限要求一致。
        PACL labelAcl = NULL;
        if (!build_low_label_acl(low, directory, &labelAcl)) {
            fprintf(stderr, "pilot-sandbox: build label failed (%lu) on %ls\n", (unsigned long)GetLastError(), path);
            return FALSE;
        }
        BOOL labelApplied = (!directory || splitChildren || sampleReadyLow) && set_root_label_only(path, labelAcl);
        if (!labelApplied && splitChildren) {
            LocalFree(labelAcl);
            fprintf(stderr, "pilot-sandbox: set root integrity label failed (%lu) on %ls\n",
                (unsigned long)GetLastError(), path);
            return FALSE;
        }
        if (!labelApplied) {
            DWORD applied = SetNamedSecurityInfoW((LPWSTR)path, SE_FILE_OBJECT, LABEL_SECURITY_INFORMATION, NULL, NULL,
                NULL, labelAcl);
            if (applied != ERROR_SUCCESS) {
                LocalFree(labelAcl);
                fprintf(stderr, "pilot-sandbox: set integrity label failed (%lu) on %ls\n", (unsigned long)applied,
                    path);
                return FALSE;
            }
        }
        LocalFree(labelAcl);
    }
    if (needChildrenWalk) {
        wchar_t pattern[PILOT_PATH_CHARS];
        if (wcslen(path) + 3 < PILOT_PATH_CHARS) {
            wcscpy(pattern, path);
            wcscat(pattern, L"\\*");
            WIN32_FIND_DATAW item;
            HANDLE find = FindFirstFileW(pattern, &item);
            if (find != INVALID_HANDLE_VALUE) {
                do {
                    if ((item.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0
                        || wcscmp(item.cFileName, L".") == 0 || wcscmp(item.cFileName, L"..") == 0) {
                        continue;
                    }
                    wchar_t child[PILOT_PATH_CHARS];
                    if (wcslen(path) + wcslen(item.cFileName) + 2 >= PILOT_PATH_CHARS) {
                        continue;
                    }
                    wcscpy(child, path);
                    wcscat(child, L"\\");
                    wcscat(child, item.cFileName);
                    if (path_is_denied(child, denies, deny_count)) {
                        continue;
                    }
                    if (!grant_write(child, capability, low, world, denies, deny_count)) {
                        fprintf(stderr, "pilot-sandbox: warning: cannot grant %ls; writes there may be denied\n",
                            child);
                    }
                } while (FindNextFileW(find, &item));
                FindClose(find);
            }
        }
    }
    return TRUE;
}

/*
 * 标签兜底：Windows 只把可继承的标签传给 SACL 未受保护的子目录，受保护的历史目录会漏掉，
 * 漏掉的目录 Low 进程写不进去。这里只读检查、缺了才补，最多扫 20000 个目录；单个失败只告警，
 * 根目录的授权仍是 fail-closed。
 */
static void ensure_tree(const wchar_t *root, PSID capability, PSID low, PSID world) {
    static int scanned = 0;
    static int fixed = 0;
    wchar_t pattern[PILOT_PATH_CHARS];
    if (wcslen(root) + 3 >= PILOT_PATH_CHARS) {
        return;
    }
    wcscpy(pattern, root);
    wcscat(pattern, L"\\*");
    WIN32_FIND_DATAW item;
    HANDLE find = FindFirstFileW(pattern, &item);
    if (find == INVALID_HANDLE_VALUE) {
        return;
    }
    do {
        if ((item.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) == 0
            || (item.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0
            || wcscmp(item.cFileName, L".") == 0 || wcscmp(item.cFileName, L"..") == 0) {
            continue;
        }
        if (scanned++ > 200000) {
            fprintf(stderr, "pilot-sandbox: warning: grant scan truncated at %d directories\n", scanned);
            break;
        }
        wchar_t child[PILOT_PATH_CHARS];
        if (wcslen(root) + wcslen(item.cFileName) + 2 >= PILOT_PATH_CHARS) {
            continue;
        }
        wcscpy(child, root);
        wcscat(child, L"\\");
        wcscat(child, item.cFileName);
        if (!acl_has_on_path(child, capability, FALSE) || !sacl_has_on_path(child, low)) {
            if (!grant_write(child, capability, low, world, NULL, 0)) {
                fprintf(stderr, "pilot-sandbox: warning: cannot grant %ls; writes there may be denied\n", child);
                continue;
            }
            fixed++;
        }
        ensure_tree(child, capability, low, world);
    } while (FindNextFileW(find, &item));
    FindClose(find);
    if (scanned > 0 && fixed > 0) {
        printf("ENSURED fixed=%d scanned=%d\n", fixed, scanned);
    }
}

static BOOL authorize(const wchar_t *path, PSID capability, PSID low, PSID world, const wchar_t *const *denies,
    int deny_count) {
    DWORD attributes = GetFileAttributesW(path);
    if (attributes == INVALID_FILE_ATTRIBUTES) {
        return FALSE;
    }
    if (!grant_write(path, capability, low, world, denies, deny_count)) {
        return FALSE;
    }
    return TRUE;
}

static wchar_t *dup_wide(const wchar_t *text) {
    size_t length = wcslen(text);
    wchar_t *copy = HeapAlloc(GetProcessHeap(), 0, (length + 1) * sizeof(wchar_t));
    if (copy != NULL) {
        wmemcpy(copy, text, length + 1);
    }
    return copy;
}

/* 单对象拒绝 ACE（只更新当前对象，不触发 SetNamedSecurityInfoW 整树同步阻塞）。 */
static BOOL apply_deny_object_only(const wchar_t *path, PSID sid, PSID low, BOOL directory, BOOL requireLowCheck) {
    PACL dacl = NULL;
    PACL sacl = NULL;
    PSECURITY_DESCRIPTOR descriptor = NULL;
    SECURITY_INFORMATION info = DACL_SECURITY_INFORMATION | (requireLowCheck ? LABEL_SECURITY_INFORMATION : 0);
    if (GetNamedSecurityInfoW((LPWSTR)path, SE_FILE_OBJECT, info, NULL, NULL, &dacl,
            requireLowCheck ? &sacl : NULL, &descriptor) != ERROR_SUCCESS) {
        return FALSE;
    }
    if (acl_has(dacl, sid, TRUE)) {
        LocalFree(descriptor);
        return TRUE;
    }
    if (requireLowCheck && !sacl_has(sacl, low)) {
        LocalFree(descriptor);
        return TRUE;
    }
    EXPLICIT_ACCESSW request;
    ZeroMemory(&request, sizeof(request));
    request.grfAccessPermissions = 0x1F01FF;
    request.grfAccessMode = DENY_ACCESS;
    request.grfInheritance = directory ? (OBJECT_INHERIT_ACE | CONTAINER_INHERIT_ACE) : NO_INHERITANCE;
    request.Trustee.TrusteeForm = TRUSTEE_IS_SID;
    request.Trustee.TrusteeType = TRUSTEE_IS_UNKNOWN;
    request.Trustee.ptstrName = (LPWSTR)sid;
    PACL updated = NULL;
    BOOL applied = FALSE;
    if (SetEntriesInAclW(1, &request, dacl, &updated) == ERROR_SUCCESS) {
        applied = set_root_dacl_only(path, updated);
        if (!applied && !directory) {
            applied = SetNamedSecurityInfoW((LPWSTR)path, SE_FILE_OBJECT, DACL_SECURITY_INFORMATION, NULL, NULL,
                updated, NULL) == ERROR_SUCCESS;
        }
        LocalFree(updated);
    }
    LocalFree(descriptor);
    return applied;
}

/*
 * .git/config、hooks、info、.pilot 是能改执行或配置状态的入口：
 * 先对根目录本身写入（OI|CI）DENY，再有界 BFS 补锁已有 Low 子项，避免上万缓存/快照文件把命令卡死。
 */
static BOOL lock_path(const wchar_t *path, PSID sid, PSID low, BOOL prepare_only) {
    DWORD attributes = GetFileAttributesW(path);
    if (attributes == INVALID_FILE_ATTRIBUTES) {
        return TRUE;
    }
    if (acl_has_on_path(path, sid, TRUE)) {
        return TRUE;
    }
    BOOL directory = (attributes & FILE_ATTRIBUTE_DIRECTORY) != 0;
    if (!directory) {
        return apply_deny_object_only(path, sid, low, FALSE, FALSE);
    }
    if (!apply_deny_object_only(path, sid, low, TRUE, FALSE)) {
        return FALSE;
    }
    wchar_t **queue = HeapAlloc(GetProcessHeap(), HEAP_ZERO_MEMORY, PILOT_LOCK_BFS_CAP * sizeof(wchar_t *));
    if (queue == NULL) {
        return TRUE;
    }
    int head = 0;
    int tail = 0;
    wchar_t *seed = dup_wide(path);
    if (seed != NULL) {
        queue[tail++] = seed;
    }
    DWORD startTick = GetTickCount();
    DWORD budgetMs = prepare_only ? PILOT_LOCK_PREPARE_BUDGET_MS : PILOT_LOCK_BUDGET_MS;
    int visited = 0;
    while (head < tail && visited < PILOT_LOCK_MAX_ENTRIES && (DWORD)(GetTickCount() - startTick) < budgetMs) {
        const wchar_t *dir = queue[head++];
        wchar_t pattern[PILOT_PATH_CHARS];
        if (wcslen(dir) + 3 >= PILOT_PATH_CHARS) {
            continue;
        }
        wcscpy(pattern, dir);
        wcscat(pattern, L"\\*");
        WIN32_FIND_DATAW item;
        HANDLE find = FindFirstFileW(pattern, &item);
        if (find == INVALID_HANDLE_VALUE) {
            continue;
        }
        do {
            if ((item.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0
                || wcscmp(item.cFileName, L".") == 0 || wcscmp(item.cFileName, L"..") == 0) {
                continue;
            }
            wchar_t child[PILOT_PATH_CHARS];
            if (wcslen(dir) + wcslen(item.cFileName) + 2 >= PILOT_PATH_CHARS) {
                continue;
            }
            wcscpy(child, dir);
            wcscat(child, L"\\");
            wcscat(child, item.cFileName);
            BOOL childIsDir = (item.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) != 0;
            apply_deny_object_only(child, sid, low, childIsDir, TRUE);
            visited++;
            if (childIsDir && tail < PILOT_LOCK_BFS_CAP) {
                wchar_t *next = dup_wide(child);
                if (next != NULL) {
                    queue[tail++] = next;
                }
            }
            if (visited >= PILOT_LOCK_MAX_ENTRIES || (DWORD)(GetTickCount() - startTick) >= budgetMs) {
                break;
            }
        } while (FindNextFileW(find, &item));
        FindClose(find);
    }
    for (int i = 0; i < tail; ++i) {
        HeapFree(GetProcessHeap(), 0, queue[i]);
    }
    HeapFree(GetProcessHeap(), 0, queue);
    return TRUE;
}

/* 授权完成后，把仓库里能改执行行为的几个入口再锁回去。 */
static void lock_git(const wchar_t *workspace, PSID sid, PSID low, BOOL prepare_only) {
    static const wchar_t *const names[] = {L".git\\config", L".git\\hooks", L".git\\info"};
    for (size_t i = 0; i < sizeof(names) / sizeof(names[0]); ++i) {
        wchar_t path[PILOT_PATH_CHARS];
        if (wcslen(workspace) + wcslen(names[i]) + 2 >= PILOT_PATH_CHARS) {
            continue;
        }
        wcscpy(path, workspace);
        wcscat(path, L"\\");
        wcscat(path, names[i]);
        lock_path(path, sid, low, prepare_only);
    }
}

static void append_argument(wchar_t *buffer, const wchar_t *argument) {
    size_t used = wcslen(buffer);
    BOOL quote = *argument == 0 || wcschr(argument, L' ') != NULL || wcschr(argument, L'\t') != NULL
        || wcschr(argument, L'"') != NULL;
    if (used > 0 && used + 1 < PILOT_MAX_COMMAND) {
        buffer[used++] = L' ';
        buffer[used] = 0;
    }
    if (!quote) {
        if (used + wcslen(argument) < PILOT_MAX_COMMAND) {
            wcscpy(buffer + used, argument);
        }
        return;
    }
    if (used + 1 < PILOT_MAX_COMMAND) {
        buffer[used++] = L'"';
        buffer[used] = 0;
    }
    const wchar_t *cursor = argument;
    while (*cursor != 0 && used + 3 < PILOT_MAX_COMMAND) {
        size_t slashes = 0;
        while (*cursor == L'\\') {
            ++slashes;
            ++cursor;
        }
        if (*cursor == L'"') {
            for (size_t i = 0; i < slashes * 2 + 1 && used + 1 < PILOT_MAX_COMMAND; ++i) {
                buffer[used++] = L'\\';
            }
            if (used + 1 < PILOT_MAX_COMMAND) {
                buffer[used++] = *cursor;
            }
            ++cursor;
        } else if (*cursor == 0) {
            for (size_t i = 0; i < slashes * 2 && used + 1 < PILOT_MAX_COMMAND; ++i) {
                buffer[used++] = L'\\';
            }
        } else {
            for (size_t i = 0; i < slashes && used + 1 < PILOT_MAX_COMMAND; ++i) {
                buffer[used++] = L'\\';
            }
            if (used + 1 < PILOT_MAX_COMMAND) {
                buffer[used++] = *cursor;
            }
            ++cursor;
        }
    }
    if (used + 2 < PILOT_MAX_COMMAND) {
        buffer[used++] = L'"';
        buffer[used] = 0;
    }
}

static int run(HANDLE token, const wchar_t *workspace, wchar_t *command_line, void *environment) {
    STARTUPINFOW startup;
    PROCESS_INFORMATION child;
    ZeroMemory(&startup, sizeof(startup));
    startup.cb = sizeof(startup);
    ZeroMemory(&child, sizeof(child));
    if (!CreateProcessAsUserW(token, NULL, command_line, NULL, NULL, TRUE, CREATE_UNICODE_ENVIRONMENT, environment,
            workspace, &startup, &child)) {
        DWORD code = GetLastError();
        fprintf(stderr, "pilot-sandbox: CreateProcessAsUser failed (%lu)\n", (unsigned long)code);
        return fail(code);
    }
    WaitForSingleObject(child.hProcess, INFINITE);
    DWORD code = 1;
    GetExitCodeProcess(child.hProcess, &code);
    CloseHandle(child.hThread);
    CloseHandle(child.hProcess);
    return (int)code;
}

/* 写入目录可能还不存在（私有临时目录每次换名字），缺了就建一层。 */
static BOOL ensure_directory(const wchar_t *path) {
    if (GetFileAttributesW(path) != INVALID_FILE_ATTRIBUTES) {
        return TRUE;
    }
    return CreateDirectoryW(path, NULL) || GetLastError() == ERROR_ALREADY_EXISTS;
}

/*
 * 目录统一算成绝对路径。CreateProcessAsUser 的 lpCurrentDirectory 必须是完整路径，
 * 传给子进程的 TEMP 也一样；调用方给相对路径时先在这里补齐。
 */
static void absolute_path(const wchar_t *input, wchar_t *buffer) {
    DWORD length = GetFullPathNameW(input, PILOT_PATH_CHARS, buffer, NULL);
    if (length == 0 || length >= PILOT_PATH_CHARS) {
        wcsncpy(buffer, input, PILOT_PATH_CHARS - 1);
        buffer[PILOT_PATH_CHARS - 1] = 0;
    }
}

/*
 * 复制父进程环境，把 TEMP/TMP 换成本次私有临时目录。
 * 不改这两个变量时，程序会往用户真实临时目录写，而那些位置对受限令牌是拒绝的。
 */
static wchar_t *child_environment(const wchar_t *temp) {
    const wchar_t *source = GetEnvironmentStringsW();
    if (source == NULL) {
        return NULL;
    }
    size_t used = 0;
    size_t capacity = PILOT_MAX_COMMAND;
    wchar_t *block = HeapAlloc(GetProcessHeap(), HEAP_ZERO_MEMORY, capacity * sizeof(wchar_t));
    if (block == NULL) {
        FreeEnvironmentStringsW((LPWCH)source);
        return NULL;
    }
    for (const wchar_t *entry = source; *entry != 0; entry += wcslen(entry) + 1) {
        if (_wcsnicmp(entry, L"TEMP=", 5) == 0 || _wcsnicmp(entry, L"TMP=", 4) == 0) {
            continue;
        }
        size_t length = wcslen(entry);
        if (used + length + 1 >= capacity) {
            continue;
        }
        wmemcpy(block + used, entry, length + 1);
        used += length + 1;
    }
    FreeEnvironmentStringsW((LPWCH)source);
    if (temp != NULL) {
        size_t length = wcslen(temp);
        if (used + 4 * length + 12 < capacity) {
            used += (size_t)swprintf(block + used, capacity - used, L"TEMP=%ls", temp) + 1;
            used += (size_t)swprintf(block + used, capacity - used, L"TMP=%ls", temp) + 1;
        }
    }
    block[used] = 0;
    block[used + 1] = 0;
    return block;
}

/* 该 DACL 是否已经给用户 WRITE_DAC + WRITE_OWNER（打 Low 标签所需的最小权利）。 */
static BOOL acl_grants_control(PACL dacl, PSID user) {
    if (dacl == NULL) {
        return FALSE;
    }
    for (WORD index = 0; index < dacl->AceCount; ++index) {
        LPVOID entry = NULL;
        if (!GetAce(dacl, index, &entry)) {
            continue;
        }
        ACCESS_ALLOWED_ACE *ace = (ACCESS_ALLOWED_ACE *)entry;
        if (ace->Header.AceType != ACCESS_ALLOWED_ACE_TYPE || !EqualSid((PSID)&ace->SidStart, user)) {
            continue;
        }
        if ((ace->Mask & (WRITE_DAC | WRITE_OWNER)) == (WRITE_DAC | WRITE_OWNER)) {
            return TRUE;
        }
    }
    return FALSE;
}

static BOOL path_has_control(const wchar_t *path, PSID user) {
    BOOL present = FALSE;
    PACL dacl = NULL;
    PSECURITY_DESCRIPTOR descriptor = NULL;
    if (GetNamedSecurityInfoW((LPWSTR)path, SE_FILE_OBJECT, DACL_SECURITY_INFORMATION, NULL, NULL, &dacl, NULL,
            &descriptor) == ERROR_SUCCESS) {
        present = acl_grants_control(dacl, user);
        LocalFree(descriptor);
    }
    return present;
}

/* 给一个目录补当前用户完全控制（OI|CI），然后回读验证。 */
static BOOL repair_directory(const wchar_t *path, PSID user) {
    DWORD attributes = GetFileAttributesW(path);
    if (attributes == INVALID_FILE_ATTRIBUTES || (attributes & FILE_ATTRIBUTE_DIRECTORY) == 0
        || (attributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0) {
        fprintf(stderr, "pilot-sandbox: repair refuses %ls (not a directory or a reparse point)\n", path);
        return FALSE;
    }
    PACL existing = NULL;
    PSECURITY_DESCRIPTOR descriptor = NULL;
    if (GetNamedSecurityInfoW((LPWSTR)path, SE_FILE_OBJECT, DACL_SECURITY_INFORMATION, NULL, NULL, &existing, NULL,
            &descriptor) != ERROR_SUCCESS) {
        return FALSE;
    }
    EXPLICIT_ACCESSW request;
    ZeroMemory(&request, sizeof(request));
    request.grfAccessPermissions = FILE_ALL_ACCESS;
    request.grfAccessMode = GRANT_ACCESS;
    request.grfInheritance = OBJECT_INHERIT_ACE | CONTAINER_INHERIT_ACE;
    request.Trustee.TrusteeForm = TRUSTEE_IS_SID;
    request.Trustee.TrusteeType = TRUSTEE_IS_USER;
    request.Trustee.ptstrName = (LPWSTR)user;
    PACL updated = NULL;
    DWORD merge = SetEntriesInAclW(1, &request, existing, &updated);
    LocalFree(descriptor);
    if (merge != ERROR_SUCCESS) {
        fprintf(stderr, "pilot-sandbox: repair merge failed (%lu) on %ls\n", (unsigned long)merge, path);
        return FALSE;
    }
    DWORD applied = SetNamedSecurityInfoW((LPWSTR)path, SE_FILE_OBJECT, DACL_SECURITY_INFORMATION, NULL, NULL, updated,
        NULL);
    LocalFree(updated);
    if (applied != ERROR_SUCCESS) {
        fprintf(stderr, "pilot-sandbox: repair apply failed (%lu) on %ls\n", (unsigned long)applied, path);
        return FALSE;
    }
    if (!path_has_control(path, user)) {
        fprintf(stderr, "pilot-sandbox: repair verification failed on %ls\n", path);
        return FALSE;
    }
    return TRUE;
}

/* 从目标往上收集祖先（含目标），到 allow_root 或盘根为止；返回层数。 */
static int collect_chain(const wchar_t *target, const wchar_t *allow_root, wchar_t chain[][PILOT_PATH_CHARS]) {
    int count = 0;
    wchar_t cursor[PILOT_PATH_CHARS];
    wcsncpy(cursor, target, PILOT_PATH_CHARS - 1);
    cursor[PILOT_PATH_CHARS - 1] = 0;
    while (count < 64) {
        wcsncpy(chain[count], cursor, PILOT_PATH_CHARS - 1);
        chain[count][PILOT_PATH_CHARS - 1] = 0;
        count++;
        size_t length = wcslen(cursor);
        if (length <= 3) {
            break;
        }
        if (allow_root != NULL && _wcsicmp(cursor, allow_root) == 0) {
            break;
        }
        while (length > 3 && cursor[length - 1] != L'\\') {
            --length;
        }
        if (length <= 3) {
            break;
        }
        cursor[length - 1] = 0;
    }
    return count;
}

/* ---------------- 修复报告 / 备份 / 回滚 ---------------- */

static FILE *repair_report = NULL;
static FILE *repair_backups = NULL;
static wchar_t repair_out_dir[PILOT_PATH_CHARS];
static wchar_t rollback_paths[64][PILOT_PATH_CHARS];
static wchar_t *rollback_sddl[64];
static int rollback_count = 0;

static char *to_utf8(const wchar_t *text) {
    int size = WideCharToMultiByte(CP_UTF8, 0, text, -1, NULL, 0, NULL, NULL);
    if (size <= 0) {
        return NULL;
    }
    char *out = HeapAlloc(GetProcessHeap(), 0, (SIZE_T)size);
    if (out == NULL) {
        return NULL;
    }
    if (WideCharToMultiByte(CP_UTF8, 0, text, -1, out, size, NULL, NULL) == 0) {
        HeapFree(GetProcessHeap(), 0, out);
        return NULL;
    }
    return out;
}

/* JSON 字符串转义，报告和备份都用 JSONL，路径里的反斜杠必须转义。 */
static void json_string(const wchar_t *text, char *out, int capacity) {
    int used = 0;
    char *raw = to_utf8(text);
    if (raw == NULL || capacity < 2) {
        out[0] = 0;
        return;
    }
    for (const char *cursor = raw; *cursor != 0 && used < capacity - 3; ++cursor) {
        if (*cursor == '\\' || *cursor == '"') {
            out[used++] = '\\';
        }
        out[used++] = *cursor;
    }
    out[used] = 0;
    HeapFree(GetProcessHeap(), 0, raw);
}

static void report_line(const char *format, const char *path, const char *result) {
    if (repair_report != NULL) {
        fprintf(repair_report, format, path, result);
        fputc('\n', repair_report);
        fflush(repair_report);
    }
}

static wchar_t *dacl_sddl(const wchar_t *path) {
    PACL dacl = NULL;
    PSECURITY_DESCRIPTOR descriptor = NULL;
    LPWSTR sddl = NULL;
    if (GetNamedSecurityInfoW((LPWSTR)path, SE_FILE_OBJECT, DACL_SECURITY_INFORMATION, NULL, NULL, &dacl, NULL,
            &descriptor) != ERROR_SUCCESS) {
        return NULL;
    }
    BOOL ok = ConvertSecurityDescriptorToStringSecurityDescriptorW(descriptor, SDDL_REVISION_1,
        DACL_SECURITY_INFORMATION, &sddl, NULL) != 0;
    LocalFree(descriptor);
    return ok ? (wchar_t *)sddl : NULL;
}

/* 记录修复前的 DACL，供 --restore-acl 回滚。 */
static void remember_backup(const wchar_t *path) {
    if (rollback_count >= 64) {
        return;
    }
    wchar_t *sddl = dacl_sddl(path);
    if (sddl == NULL) {
        return;
    }
    char escapedPath[PILOT_PATH_CHARS * 2];
    char escapedSddl[PILOT_PATH_CHARS * 2];
    json_string(path, escapedPath, (int)sizeof(escapedPath));
    json_string(sddl, escapedSddl, (int)sizeof(escapedSddl));
    if (repair_backups != NULL) {
        fprintf(repair_backups, "{\"path\":\"%s\",\"sddl\":\"%s\"}\n", escapedPath, escapedSddl);
        fflush(repair_backups);
    }
    wcsncpy(rollback_paths[rollback_count], path, PILOT_PATH_CHARS - 1);
    rollback_paths[rollback_count][PILOT_PATH_CHARS - 1] = 0;
    rollback_sddl[rollback_count] = sddl;
    rollback_count++;
}

static int restore_dacl(const wchar_t *path, const wchar_t *sddl) {
    PSECURITY_DESCRIPTOR descriptor = NULL;
    if (!ConvertStringSecurityDescriptorToSecurityDescriptorW(sddl, SDDL_REVISION_1, &descriptor, NULL)) {
        fprintf(stderr, "pilot-sandbox: restore cannot parse the SDDL (%lu)\n", (unsigned long)GetLastError());
        return PILOT_RUNNER_FAILURE;
    }
    BOOL present = FALSE;
    PACL dacl = NULL;
    BOOL defaulted = FALSE;
    BOOL ok = GetSecurityDescriptorDacl(descriptor, &present, &dacl, &defaulted) != 0 && present;
    DWORD applied = ok ? SetNamedSecurityInfoW((LPWSTR)path, SE_FILE_OBJECT, DACL_SECURITY_INFORMATION, NULL, NULL, dacl,
                            NULL)
                       : ERROR_INVALID_PARAMETER;
    LocalFree(descriptor);
    if (applied != ERROR_SUCCESS) {
        fprintf(stderr, "pilot-sandbox: restore failed (%lu) on %ls\n", (unsigned long)applied, path);
        return PILOT_RUNNER_FAILURE;
    }
    printf("RESTORE ok %ls\n", path);
    return 0;
}

/* 反向写一份回滚脚本：每个被改过的目录一条 --restore-acl。 */
static void write_restore_script(const wchar_t *runner) {
    if (repair_out_dir[0] == 0 || rollback_count == 0) {
        return;
    }
    wchar_t file[PILOT_PATH_CHARS];
    if (swprintf(file, PILOT_PATH_CHARS, L"%ls\\acl-restore.ps1", repair_out_dir) <= 0) {
        return;
    }
    FILE *script = _wfopen(file, L"wb");
    if (script == NULL) {
        return;
    }
    fprintf(script, "# Rollback: restore every changed DACL in reverse order\n");
    for (int i = rollback_count - 1; i >= 0; --i) {
        // 路径和 SDDL 直接用宽字符输出：这里不是 JSON，不能再带 JSON 转义的反斜杠。
        fprintf(script, "& '%ls' --restore-acl \"%ls\" \"%ls\"\n", runner, rollback_paths[i], rollback_sddl[i]);
    }
    fclose(script);
    printf("ROLLBACK %ls\n", file);
}

static void close_repair_files(void) {
    if (repair_report != NULL) {
        fclose(repair_report);
        repair_report = NULL;
    }
    if (repair_backups != NULL) {
        fclose(repair_backups);
        repair_backups = NULL;
    }
    for (int i = 0; i < rollback_count; ++i) {
        if (rollback_sddl[i] != NULL) {
            LocalFree(rollback_sddl[i]);
            rollback_sddl[i] = NULL;
        }
    }
    rollback_count = 0;
}

/*
 * 诊断并修复：链路上缺 WRITE_DAC/WRITE_OWNER 的目录补当前用户完全控制，逐条回读验证，
 * 再对目标子树做有界扫描。只加权限、不动 owner、不删 deny、不跟 reparse point。
 * 给了 out 目录时写 acl-report.jsonl / acl-backup.jsonl / acl-restore.ps1，形成可回滚闭环。
 */
static int repair_acl(const wchar_t *target, const wchar_t *allow_root, const wchar_t *out, const wchar_t *runner) {
    if (out != NULL) {
        wcsncpy(repair_out_dir, out, PILOT_PATH_CHARS - 1);
        repair_out_dir[PILOT_PATH_CHARS - 1] = 0;
        ensure_directory(repair_out_dir);
        wchar_t file[PILOT_PATH_CHARS];
        if (swprintf(file, PILOT_PATH_CHARS, L"%ls\\acl-report.jsonl", repair_out_dir) > 0) {
            repair_report = _wfopen(file, L"ab");
        }
        if (swprintf(file, PILOT_PATH_CHARS, L"%ls\\acl-backup.jsonl", repair_out_dir) > 0) {
            repair_backups = _wfopen(file, L"ab");
        }
    }
    PSID user = current_user_sid();
    if (user == NULL) {
        fprintf(stderr, "pilot-sandbox: repair cannot read the current user SID\n");
        close_repair_files();
        return PILOT_RUNNER_FAILURE;
    }
    wchar_t chain[64][PILOT_PATH_CHARS];
    int count = collect_chain(target, allow_root, chain);
    int repaired = 0;
    int verified = 0;
    int failed = 0;
    /* 从最上层往下修：父目录没有 WRITE_DAC 时，子目录的修复也会被拒绝。 */
    for (int i = count - 1; i >= 0; --i) {
        char escaped[PILOT_PATH_CHARS * 2];
        json_string(chain[i], escaped, (int)sizeof(escaped));
        if (path_has_control(chain[i], user)) {
            verified++;
            printf("REPAIR ok %ls (already has control)\n", chain[i]);
            report_line("{\"path\":\"%s\",\"result\":\"%s\"}", escaped, "already");
            continue;
        }
        remember_backup(chain[i]);
        if (repair_directory(chain[i], user)) {
            repaired++;
            verified++;
            printf("REPAIR ok %ls (granted full control)\n", chain[i]);
            report_line("{\"path\":\"%s\",\"result\":\"%s\"}", escaped, "repaired");
        } else {
            failed++;
            printf("REPAIR failed %ls\n", chain[i]);
            report_line("{\"path\":\"%s\",\"result\":\"%s\"}", escaped, "failed");
        }
    }
    /* 目标子树里有界扫描：只修缺控制权的目录，最多 5000 个。 */
    if (GetFileAttributesW(target) != INVALID_FILE_ATTRIBUTES) {
        wchar_t pattern[PILOT_PATH_CHARS];
        if (wcslen(target) + 3 < PILOT_PATH_CHARS) {
            wcscpy(pattern, target);
            wcscat(pattern, L"\\*");
            WIN32_FIND_DATAW item;
            HANDLE find = FindFirstFileW(pattern, &item);
            if (find != INVALID_HANDLE_VALUE) {
                int scanned = 0;
                do {
                    if (scanned++ > 5000) {
                        printf("REPAIR truncated subtree scan at %d entries\n", scanned);
                        break;
                    }
                    if ((item.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) == 0
                        || (item.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0
                        || wcscmp(item.cFileName, L".") == 0 || wcscmp(item.cFileName, L"..") == 0) {
                        continue;
                    }
                    wchar_t child[PILOT_PATH_CHARS];
                    if (wcslen(target) + wcslen(item.cFileName) + 2 >= PILOT_PATH_CHARS) {
                        continue;
                    }
                    wcscpy(child, target);
                    wcscat(child, L"\\");
                    wcscat(child, item.cFileName);
                    if (path_has_control(child, user)) {
                        continue;
                    }
                    char escaped[PILOT_PATH_CHARS * 2];
                    json_string(child, escaped, (int)sizeof(escaped));
                    remember_backup(child);
                    if (repair_directory(child, user)) {
                        repaired++;
                        verified++;
                        printf("REPAIR ok %ls (granted full control)\n", child);
                        report_line("{\"path\":\"%s\",\"result\":\"%s\"}", escaped, "repaired");
                    } else {
                        failed++;
                        printf("REPAIR failed %ls\n", child);
                        report_line("{\"path\":\"%s\",\"result\":\"%s\"}", escaped, "failed");
                    }
                } while (FindNextFileW(find, &item));
                FindClose(find);
            }
        }
    }
    /* 受保护 SACL 的子树不继承工作区授权：修复时顺手把缺 ACE/标签的目录补齐。 */
    {
        PSID capability = capability_sid(target);
        PSID worldSid = well_known_sid(WinWorldSid);
        PSID lowSid = well_known_sid(WinLowLabelSid);
        if (capability != NULL && worldSid != NULL && lowSid != NULL) {
            ensure_tree(target, capability, lowSid, worldSid);
        }
        if (capability != NULL) {
            FreeSid(capability);
        }
        if (worldSid != NULL) {
            LocalFree(worldSid);
        }
        if (lowSid != NULL) {
            LocalFree(lowSid);
        }
    }
    write_restore_script(runner);
    const char *nextAction = failed > 0 ? "stop" : (repaired > 0 ? "verify_original_confined_operation" : "stop");
    printf("RECAP repaired=%d verified=%d failed=%d nextAction=%s\n", repaired, verified, failed, nextAction);
    if (repair_report != NULL) {
        fprintf(repair_report, "{\"recap\":true,\"repaired\":%d,\"verified\":%d,\"failed\":%d,\"nextAction\":\"%s\"}\n",
            repaired, verified, failed, nextAction);
        fflush(repair_report);
    }
    close_repair_files();
    LocalFree(user);
    return failed == 0 ? 0 : PILOT_RUNNER_FAILURE;
}

static int probe(void) {
    int status = PILOT_RUNNER_FAILURE;
    PSID capability = capability_sid(L"probe");
    PSID cache = capability_sid(L"pilot-cache");
    PSID world = well_known_sid(WinWorldSid);
    PSID low = well_known_sid(WinLowLabelSid);
    PSID logon = current_logon_sid();
    if (capability != NULL && cache != NULL && world != NULL && low != NULL && logon != NULL) {
        HANDLE token = restricted_token(capability, cache, logon, world);
        if (token == NULL) {
            status = fail(GetLastError());
        } else if (!lower_integrity(token, low)) {
            status = fail(GetLastError());
        } else {
            status = 0;
        }
        if (token != NULL) {
            CloseHandle(token);
        }
    } else {
        status = fail(GetLastError());
    }
    if (capability != NULL) {
        FreeSid(capability);
    }
    if (cache != NULL) {
        FreeSid(cache);
    }
    if (world != NULL) {
        LocalFree(world);
    }
    if (low != NULL) {
        LocalFree(low);
    }
    if (logon != NULL) {
        LocalFree(logon);
    }
    return status;
}

int main(void) {
    int status = PILOT_RUNNER_FAILURE;
    int argc = 0;
    wchar_t **argv = CommandLineToArgvW(GetCommandLineW(), &argc);
    const wchar_t *workspace = NULL;
    const wchar_t *workdir = NULL;
    const wchar_t *temp = NULL;
    BOOL read_only = FALSE;
    BOOL prepare_only = FALSE;
    static wchar_t workspace_path[PILOT_PATH_CHARS];
    static wchar_t workdir_path[PILOT_PATH_CHARS];
    static wchar_t temp_path[PILOT_PATH_CHARS];
    static wchar_t write_paths[PILOT_MAX_WRITES][PILOT_PATH_CHARS];
    static wchar_t deny_paths[PILOT_MAX_DENIES][PILOT_PATH_CHARS];
    const wchar_t *writes[PILOT_MAX_WRITES];
    const wchar_t *denies[PILOT_MAX_DENIES];
    int write_count = 0;
    int deny_count = 0;
    PSID sid = NULL;
    PSID cache = NULL;
    PSID world = NULL;
    PSID low = NULL;
    PSID logon = NULL;
    HANDLE token = NULL;
    wchar_t *command_line = NULL;
    wchar_t *environment = NULL;
    if (argv == NULL) {
        return fail(GetLastError());
    }
    if (argc >= 2 && wcscmp(argv[1], L"--probe") == 0) {
        status = probe();
        LocalFree(argv);
        return status;
    }
    if (argc >= 3 && wcscmp(argv[1], L"--repair-acl") == 0) {
        static wchar_t repair_path[PILOT_PATH_CHARS];
        static wchar_t allow_root[PILOT_PATH_CHARS];
        static wchar_t out_dir[PILOT_PATH_CHARS];
        absolute_path(argv[2], repair_path);
        const wchar_t *allow = NULL;
        const wchar_t *out = NULL;
        for (int i = 3; i + 1 < argc; ++i) {
            if (wcscmp(argv[i], L"--allow-root") == 0) {
                absolute_path(argv[i + 1], allow_root);
                allow = allow_root;
            } else if (wcscmp(argv[i], L"--out") == 0) {
                absolute_path(argv[i + 1], out_dir);
                out = out_dir;
            }
        }
        status = repair_acl(repair_path, allow, out, argv[0]);
        LocalFree(argv);
        return status;
    }
    if (argc >= 4 && wcscmp(argv[1], L"--restore-acl") == 0) {
        static wchar_t restore_path[PILOT_PATH_CHARS];
        absolute_path(argv[2], restore_path);
        status = restore_dacl(restore_path, argv[3]);
        LocalFree(argv);
        return status;
    }
    int index = 1;
    for (; index < argc; ++index) {
        if (wcscmp(argv[index], L"--") == 0) {
            ++index;
            break;
        }
        if (wcscmp(argv[index], L"--read-only") == 0) {
            read_only = TRUE;
            continue;
        }
        if (wcscmp(argv[index], L"--prepare") == 0) {
            prepare_only = TRUE;
            continue;
        }
        if (index + 1 >= argc) {
            fprintf(stderr, "pilot-sandbox: %ls needs a value\n", argv[index]);
            goto done;
        }
        const wchar_t *value = argv[index + 1];
        if (wcscmp(argv[index], L"--workspace") == 0) {
            absolute_path(value, workspace_path);
            workspace = workspace_path;
        } else if (wcscmp(argv[index], L"--workdir") == 0) {
            absolute_path(value, workdir_path);
            workdir = workdir_path;
        } else if (wcscmp(argv[index], L"--temp") == 0) {
            absolute_path(value, temp_path);
            temp = temp_path;
            if (write_count >= PILOT_MAX_WRITES) {
                fprintf(stderr, "pilot-sandbox: too many writable paths (limit %d)\n", PILOT_MAX_WRITES);
                goto done;
            }
            writes[write_count++] = temp;
        } else if (wcscmp(argv[index], L"--write") == 0) {
            if (write_count >= PILOT_MAX_WRITES) {
                fprintf(stderr, "pilot-sandbox: too many --write paths (limit %d): %ls\n", PILOT_MAX_WRITES, value);
                goto done;
            }
            absolute_path(value, write_paths[write_count]);
            writes[write_count] = write_paths[write_count];
            ++write_count;
        } else if (wcscmp(argv[index], L"--deny") == 0) {
            if (deny_count >= PILOT_MAX_DENIES) {
                fprintf(stderr, "pilot-sandbox: too many --deny paths (limit %d): %ls\n", PILOT_MAX_DENIES, value);
                goto done;
            }
            absolute_path(value, deny_paths[deny_count]);
            denies[deny_count] = deny_paths[deny_count];
            ++deny_count;
        } else {
            fprintf(stderr, "pilot-sandbox: unknown option %ls\n", argv[index]);
            goto done;
        }
        ++index;
    }
    if (workspace == NULL || (!prepare_only && index >= argc)) {
        fprintf(stderr, "pilot-sandbox: usage: --workspace DIR [--workdir DIR] [--temp DIR] [--write DIR]... [--deny PATH]... [--prepare] [-- command args...]\n");
        goto done;
    }
    if (temp != NULL && path_inside(temp, workspace)) {
        fprintf(stderr,
            "pilot-sandbox: private temp directory must be outside the workspace (workspace=%ls temp=%ls); "
            "set TEMP/TMP outside the workspace, or move the data directory\n",
            workspace, temp);
        goto done;
    }
    if (temp != NULL && !ensure_directory(temp)) {
        fprintf(stderr, "pilot-sandbox: cannot create the private temp directory (%lu)\n", (unsigned long)GetLastError());
        goto done;
    }
    if (temp != NULL) {
        // 私有临时目录是我们自己建的，先补当前用户完全控制：打 Low 标签需要 WRITE_OWNER，
        // 而 owner 隐式只有 WRITE_DAC。已经具备控制权时直接跳过，避免复用临时目录每次重铺子树；失败就 fail-closed。
        PSID owner = current_user_sid();
        BOOL ready = owner != NULL && (path_has_control(temp, owner) || repair_directory(temp, owner));
        if (owner != NULL) {
            LocalFree(owner);
        }
        if (!ready) {
            fprintf(stderr, "pilot-sandbox: cannot prepare the private temp directory %ls\n", temp);
            goto done;
        }
    }
    sid = capability_sid(workspace);
    cache = capability_sid(L"pilot-cache");
    world = well_known_sid(WinWorldSid);
    low = well_known_sid(WinLowLabelSid);
    logon = current_logon_sid();
    if (sid == NULL || cache == NULL || world == NULL || low == NULL || logon == NULL) {
        fprintf(stderr, "pilot-sandbox: cannot build the restricting SID list\n");
        status = fail(GetLastError());
        goto done;
    }
    if (!read_only) {
        static const wchar_t *const gitLocks[] = {L".git\\config", L".git\\hooks", L".git\\info"};
        size_t workspaceLen = wcslen(workspace);
        BOOL hasTrailingSlash = workspaceLen > 0 && workspace[workspaceLen - 1] == L'\\';
        for (size_t i = 0; i < sizeof(gitLocks) / sizeof(gitLocks[0]); ++i) {
            wchar_t candidate[PILOT_PATH_CHARS];
            if (workspaceLen + wcslen(gitLocks[i]) + 2 >= PILOT_PATH_CHARS) {
                continue;
            }
            wcscpy(candidate, workspace);
            if (!hasTrailingSlash) {
                wcscat(candidate, L"\\");
            }
            wcscat(candidate, gitLocks[i]);
            BOOL seen = FALSE;
            for (int j = 0; j < deny_count; ++j) {
                if (denies[j] != NULL && _wcsicmp(denies[j], candidate) == 0) {
                    seen = TRUE;
                    break;
                }
            }
            if (!seen && deny_count < PILOT_MAX_DENIES) {
                wcsncpy(deny_paths[deny_count], candidate, PILOT_PATH_CHARS - 1);
                deny_paths[deny_count][PILOT_PATH_CHARS - 1] = 0;
                denies[deny_count] = deny_paths[deny_count];
                ++deny_count;
            }
        }
    }
    if (!read_only && !authorize(workspace, sid, low, world, denies, deny_count)) {
        fprintf(stderr,
            "pilot-sandbox: cannot grant write access to the workspace; run "
            "scripts/repair-windows-sandbox-acl.ps1 -Path \"%ls\" to repair Windows file permissions "
            "(if that fails, check the runner itself is not inside a Low-integrity directory: icacls \"%ls\")\n",
            workspace, argv[0]);
        goto done;
    }
    for (int i = 0; i < write_count; ++i) {
        // 工作区和本次临时目录用工作区能力 SID；构建缓存等共享目录用固定的 cache SID，
        // 避免每换一个工作区就给 .m2 之类的大目录重铺一遍 ACL。
        BOOL owned = path_inside(writes[i], workspace)
            || (temp != NULL && _wcsicmp(writes[i], temp) == 0);
        PSID writeSid = owned ? sid : cache;
        if (!authorize(writes[i], writeSid, low, world, denies, deny_count)) {
            fprintf(stderr,
                "pilot-sandbox: cannot grant write access to %ls; run "
                "scripts/repair-windows-sandbox-acl.ps1 -Path \"%ls\" to repair Windows file permissions\n",
                writes[i], workspace);
            goto done;
        }
    }
    if (!read_only) {
        lock_git(workspace, sid, low, prepare_only);
    }
    for (int i = 0; i < deny_count; ++i) {
        lock_path(denies[i], sid, low, prepare_only);
    }
    if (prepare_only) {
        status = 0;
        goto done;
    }
    token = restricted_token(sid, cache, logon, world);
    if (token == NULL) {
        fprintf(stderr, "pilot-sandbox: cannot create the restricted token (%lu)\n", (unsigned long)GetLastError());
        goto done;
    }
    if (!lower_integrity(token, low) || !extend_default_dacl(token, sid) || !extend_default_dacl(token, world)) {
        fprintf(stderr, "pilot-sandbox: cannot lower the restricted token (%lu)\n", (unsigned long)GetLastError());
        goto done;
    }
    command_line = HeapAlloc(GetProcessHeap(), HEAP_ZERO_MEMORY, PILOT_MAX_COMMAND * sizeof(wchar_t));
    environment = child_environment(temp);
    if (command_line == NULL || environment == NULL) {
        goto done;
    }
    for (int i = index; i < argc; ++i) {
        append_argument(command_line, argv[i]);
    }
    status = run(token, workdir != NULL ? workdir : workspace, command_line, environment);
done:
    if (environment != NULL) {
        HeapFree(GetProcessHeap(), 0, environment);
    }
    if (command_line != NULL) {
        HeapFree(GetProcessHeap(), 0, command_line);
    }
    if (token != NULL) {
        CloseHandle(token);
    }
    if (sid != NULL) {
        FreeSid(sid);
    }
    if (cache != NULL) {
        FreeSid(cache);
    }
    if (world != NULL) {
        LocalFree(world);
    }
    if (low != NULL) {
        LocalFree(low);
    }
    if (logon != NULL) {
        LocalFree(logon);
    }
    LocalFree(argv);
    return status;
}
#else
int main(void) {
    return 1;
}
#endif
