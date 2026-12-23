package com.pilot.core.message;

import java.util.Set;

/**
 * 工具名常量表（已写入历史会话与权限配置，取值不可变更；仅收录跨模块引用的工具名）
 */
public final class ToolNames {

    // 文件读写、代码导航与版本控制
    public static final String READ_FILE = "read_file";
    public static final String LIST_DIR = "list_dir";
    public static final String GLOB_FILES = "glob_files";
    public static final String SEARCH_TEXT = "search_text";
    public static final String EDIT_FILE = "edit_file";
    public static final String WRITE_FILE = "write_file";
    public static final String CREATE_FILE = "create_file";
    public static final String DELETE_FILE = "delete_file";
    public static final String MOVE_FILE = "move_file";
    public static final String APPLY_PATCH = "apply_patch";
    public static final String ANCHORED_EDIT = "anchored_edit";
    public static final String READ_SYMBOL = "read_symbol";
    public static final String IMPACT_RADIUS = "impact_radius";
    public static final String GIT_BRANCH = "git_branch";
    public static final String GIT_COMMIT = "git_commit";
    public static final String GIT_STASH = "git_stash";

    // 命令执行与服务管理
    public static final String RUN_COMMAND = "run_command";
    public static final String COMMAND_STATUS = "command_status";
    public static final String COMMAND_LOGS = "command_logs";
    public static final String COMMAND_INPUT = "command_input";
    public static final String STOP_COMMAND = "stop_command";
    public static final String MANAGE_SERVICE = "manage_service";
    public static final String RUN_E2E_SPEC = "run_e2e_spec";

    // 网络检索与抓取
    public static final String WEB_SEARCH = "web_search";
    public static final String WEB_FETCH = "web_fetch";

    // 计划、技能、交互与多模态能力
    public static final String UPDATE_PLAN = "update_plan";
    public static final String CLASSIFY_REQUEST = "classify_request";
    public static final String REQUEST_PLAN_APPROVAL = "request_plan_approval";
    public static final String USE_SKILL = "use_skill";
    public static final String READ_TOOL_OUTPUT = "read_tool_output";
    public static final String ASK_USER = "ask_user";
    public static final String PREPARE_RUNTIME = "prepare_runtime";
    public static final String OFFICE = "office";
    public static final String BROWSER = "browser";
    public static final String BROWSER_AGENT = "browser_agent";

    // 由 pilot-server 注册的工具（core 提示词分段与上下文统计需识别）
    public static final String SPAWN_AGENT = "spawn_agent";
    public static final String SEND_AGENT_MESSAGE = "send_agent_message";
    public static final String WAIT_AGENTS = "wait_agents";
    public static final String CLOSE_AGENT = "close_agent";
    public static final String MERGE_AGENT_WORKTREE = "merge_agent_worktree";
    public static final String COORDINATE_SESSION = "coordinate_session";
    public static final String DELEGATE_SESSION = "delegate_session";
    public static final String SWARM_BOARD = "swarm_board";
    public static final String RUN_PIPELINE = "run_pipeline";
    public static final String MAP_REDUCE = "map_reduce";
    public static final String SEARCH_HISTORY = "search_history";
    public static final String SEARCH_MEMORY = "search_memory";
    public static final String PROMOTE_GOAL = "promote_goal";
    public static final String RECORD_RESEARCH = "record_research";
    public static final String RECORD_HYPOTHESIS = "record_hypothesis";
    public static final String WAIT_UNTIL = "wait_until";

    // 直接修改工作区文件的工具集合
    public static final Set<String> FILE_EDITS = Set.of(
            EDIT_FILE, WRITE_FILE, CREATE_FILE, DELETE_FILE, MOVE_FILE, APPLY_PATCH, ANCHORED_EDIT);

    private ToolNames() {
    }
}
