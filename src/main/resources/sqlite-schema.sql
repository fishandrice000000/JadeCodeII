CREATE TABLE service_state (
    singleton INTEGER PRIMARY KEY CHECK(singleton=1),
    database_id TEXT NOT NULL,
    model_source TEXT
);

CREATE TABLE store_counters (
    name TEXT PRIMARY KEY NOT NULL,
    value INTEGER NOT NULL CHECK(value>=0)
);

CREATE TABLE tasks (
    id TEXT PRIMARY KEY NOT NULL,
    current_version INTEGER NOT NULL,
    created_order INTEGER NOT NULL,
    FOREIGN KEY(id,current_version) REFERENCES task_versions(task_id,version) DEFERRABLE INITIALLY DEFERRED
);

CREATE TABLE task_versions (
    task_id TEXT NOT NULL REFERENCES tasks(id),
    version INTEGER NOT NULL,
    content_version INTEGER NOT NULL,
    goal TEXT NOT NULL,
    constraints TEXT NOT NULL,
    memory TEXT NOT NULL,
    covered_history TEXT NOT NULL,
    description TEXT NOT NULL,
    edits TEXT NOT NULL,
    definition_changed INTEGER NOT NULL CHECK(definition_changed IN (0,1)),
    content_changed INTEGER NOT NULL CHECK(content_changed IN (0,1)),
    created_order INTEGER NOT NULL,
    PRIMARY KEY(task_id,version),
    CHECK(content_version BETWEEN 1 AND version)
);

CREATE TABLE sessions (
    id TEXT PRIMARY KEY NOT NULL,
    workspace_path TEXT NOT NULL,
    task_id TEXT NOT NULL REFERENCES tasks(id),
    rollout_registered_through INTEGER NOT NULL DEFAULT 0,
    authorization_mode TEXT NOT NULL DEFAULT 'NORMAL' CHECK(authorization_mode IN ('NORMAL','YOLO')),
    UNIQUE(id,task_id)
);

CREATE TABLE executor_runs (
    id TEXT PRIMARY KEY NOT NULL,
    session_id TEXT NOT NULL REFERENCES sessions(id),
    run_no INTEGER NOT NULL CHECK(run_no>0),
    accepted_order INTEGER NOT NULL UNIQUE,
    status TEXT NOT NULL CHECK(status IN ('QUEUED','RUNNING','COMPLETED','ABORTED')),
    phase TEXT CHECK(phase IN ('WORK','VERIFICATION')),
    status_reason TEXT,
    abort_intent TEXT,
    reply_limit INTEGER NOT NULL CHECK(reply_limit>0),
    authorization_mode TEXT NOT NULL CHECK(authorization_mode IN ('NORMAL','YOLO')),
    accepted_at INTEGER NOT NULL,
    started_at INTEGER,
    finished_at INTEGER,
    UNIQUE(session_id,run_no),
    UNIQUE(id,session_id),
    CHECK((started_at IS NULL)=(phase IS NULL)),
    CHECK((status='QUEUED' AND started_at IS NULL AND finished_at IS NULL) OR (status='RUNNING' AND started_at IS NOT NULL AND finished_at IS NULL) OR (status='COMPLETED' AND started_at IS NOT NULL AND finished_at IS NOT NULL) OR (status='ABORTED' AND finished_at IS NOT NULL)),
    CHECK(status NOT IN ('COMPLETED','ABORTED') OR abort_intent IS NULL)
);

CREATE UNIQUE INDEX executor_runs_one_unfinished ON executor_runs(session_id) WHERE status IN ('QUEUED','RUNNING');

CREATE TABLE verifier_runs (
    id TEXT PRIMARY KEY NOT NULL,
    session_id TEXT NOT NULL REFERENCES sessions(id),
    executor_run_id TEXT NOT NULL,
    executor_final_reply_id TEXT NOT NULL UNIQUE REFERENCES model_replies(id),
    delivery_goal TEXT NOT NULL,
    goal_message_id TEXT NOT NULL REFERENCES session_input_messages(id),
    content_digest TEXT NOT NULL,
    copy_id TEXT NOT NULL,
    copy_path TEXT NOT NULL,
    copy_state TEXT NOT NULL CHECK(copy_state IN ('ACTIVE','PENDING_CLEANUP','CLEANED')),
    reply_limit INTEGER NOT NULL CHECK(reply_limit>0),
    created_order INTEGER NOT NULL,
    status TEXT NOT NULL CHECK(status IN ('PREPARING','ACCEPTED','RUNNING','COMPLETED','ABORTED')),
    status_reason TEXT,
    accepted_at INTEGER,
    started_at INTEGER,
    finished_at INTEGER,
    FOREIGN KEY(executor_run_id,session_id) REFERENCES executor_runs(id,session_id),
    CHECK((status='PREPARING' AND accepted_at IS NULL AND started_at IS NULL AND finished_at IS NULL) OR (status='ACCEPTED' AND accepted_at IS NOT NULL AND started_at IS NULL AND finished_at IS NULL) OR (status='RUNNING' AND accepted_at IS NOT NULL AND started_at IS NOT NULL AND finished_at IS NULL) OR (status='COMPLETED' AND accepted_at IS NOT NULL AND finished_at IS NOT NULL) OR (status='ABORTED' AND finished_at IS NOT NULL))
);

CREATE UNIQUE INDEX verifier_runs_one_in_flight ON verifier_runs(executor_run_id) WHERE status IN ('PREPARING','ACCEPTED','RUNNING');

CREATE TABLE curator_runs (
    id TEXT PRIMARY KEY NOT NULL,
    task_id TEXT NOT NULL REFERENCES tasks(id),
    base_version INTEGER NOT NULL,
    frozen_materials TEXT NOT NULL,
    draft_revision INTEGER NOT NULL DEFAULT 0 CHECK(draft_revision>=0),
    draft_edits TEXT NOT NULL DEFAULT '[]',
    settings_snapshot TEXT NOT NULL,
    review_progress TEXT NOT NULL DEFAULT '{}',
    reply_limit INTEGER NOT NULL CHECK(reply_limit>0),
    status TEXT NOT NULL CHECK(status IN ('RUNNING','COMPLETED','ABORTED')),
    status_reason TEXT,
    started_at INTEGER NOT NULL,
    finished_at INTEGER,
    submission_tool_call_id TEXT UNIQUE REFERENCES agent_tool_calls(id),
    submission_snapshot TEXT,
    publication_status TEXT CHECK(publication_status IN ('PENDING','PUBLISHED','NO_CHANGE','REJECTED','STALE_BASE','FAILED')),
    publication_reason TEXT,
    published_version INTEGER,
    FOREIGN KEY(task_id,base_version) REFERENCES task_versions(task_id,version),
    FOREIGN KEY(task_id,published_version) REFERENCES task_versions(task_id,version),
    CHECK((status='RUNNING')=(finished_at IS NULL)),
    CHECK((submission_tool_call_id IS NULL)=(submission_snapshot IS NULL)),
    CHECK((submission_tool_call_id IS NULL)=(publication_status IS NULL)),
    CHECK((published_version IS NOT NULL)=(publication_status IS 'PUBLISHED'))
);

CREATE UNIQUE INDEX curator_runs_one_in_flight ON curator_runs(task_id) WHERE status='RUNNING' OR publication_status='PENDING';

CREATE UNIQUE INDEX curator_runs_one_publisher ON curator_runs(task_id,published_version) WHERE published_version IS NOT NULL;

CREATE TABLE executor_turns (
    id TEXT PRIMARY KEY NOT NULL,
    executor_run_id TEXT NOT NULL REFERENCES executor_runs(id),
    turn_no INTEGER NOT NULL CHECK(turn_no>0),
    input_snapshot TEXT NOT NULL,
    goal_message_id TEXT REFERENCES session_input_messages(id),
    attempt_count INTEGER NOT NULL DEFAULT 0 CHECK(attempt_count>=0),
    created_at INTEGER NOT NULL,
    UNIQUE(executor_run_id,turn_no)
);

CREATE INDEX executor_turns_with_task_injection ON executor_turns(executor_run_id,turn_no)
    WHERE json_extract(input_snapshot,'$.taskInjectionIndex') IS NOT NULL;

CREATE TABLE verifier_turns (
    id TEXT PRIMARY KEY NOT NULL,
    verifier_run_id TEXT NOT NULL REFERENCES verifier_runs(id),
    turn_no INTEGER NOT NULL CHECK(turn_no>0),
    input_snapshot TEXT NOT NULL,
    attempt_count INTEGER NOT NULL DEFAULT 0 CHECK(attempt_count>=0),
    created_at INTEGER NOT NULL,
    UNIQUE(verifier_run_id,turn_no),
    UNIQUE(id,verifier_run_id)
);

CREATE TABLE curator_turns (
    id TEXT PRIMARY KEY NOT NULL,
    curator_run_id TEXT NOT NULL REFERENCES curator_runs(id),
    turn_no INTEGER NOT NULL CHECK(turn_no>0),
    input_snapshot TEXT NOT NULL,
    attempt_count INTEGER NOT NULL DEFAULT 0 CHECK(attempt_count>=0),
    created_at INTEGER NOT NULL,
    UNIQUE(curator_run_id,turn_no)
);

CREATE TABLE model_attempts (
    attempt_id TEXT PRIMARY KEY NOT NULL,
    request_id TEXT NOT NULL,
    attempt_no INTEGER NOT NULL CHECK(attempt_no>0),
    purpose TEXT NOT NULL CHECK(purpose IN ('EXECUTOR','VERIFIER','CURATOR','DELIVERY','ROLLOUT','COMPACTION')),
    executor_turn_id TEXT REFERENCES executor_turns(id),
    verifier_turn_id TEXT REFERENCES verifier_turns(id),
    curator_turn_id TEXT REFERENCES curator_turns(id),
    executor_run_id TEXT REFERENCES executor_runs(id),
    candidate_turn_no INTEGER CHECK(candidate_turn_no>0),
    rollout_request_id TEXT REFERENCES task_rollout_requests(id),
    provider TEXT NOT NULL,
    model TEXT NOT NULL,
    started_at INTEGER NOT NULL,
    UNIQUE(request_id,attempt_no),
    UNIQUE(attempt_id,purpose,request_id),
    CHECK((executor_turn_id IS NOT NULL)+(verifier_turn_id IS NOT NULL)+(curator_turn_id IS NOT NULL)=
        CASE WHEN purpose IN ('EXECUTOR','VERIFIER','CURATOR','COMPACTION') THEN 1 ELSE 0 END),
    CHECK(CASE purpose
        WHEN 'EXECUTOR' THEN executor_turn_id IS NOT NULL AND request_id=executor_turn_id
        WHEN 'VERIFIER' THEN verifier_turn_id IS NOT NULL AND request_id=verifier_turn_id
        WHEN 'CURATOR' THEN curator_turn_id IS NOT NULL AND request_id=curator_turn_id
        WHEN 'COMPACTION' THEN curator_turn_id IS NULL
        ELSE 1 END),
    CHECK((executor_run_id IS NOT NULL)=(purpose IN ('DELIVERY','COMPACTION'))),
    CHECK((candidate_turn_no IS NOT NULL)=(purpose='DELIVERY')),
    CHECK((rollout_request_id IS NOT NULL)=(purpose='ROLLOUT'))
);

CREATE TABLE model_attempt_usage (
    attempt_id TEXT PRIMARY KEY NOT NULL REFERENCES model_attempts(attempt_id),
    provider TEXT NOT NULL,
    model TEXT NOT NULL,
    input_tokens INTEGER CHECK(input_tokens>=0),
    cache_read_tokens INTEGER CHECK(cache_read_tokens>=0),
    cache_write_tokens INTEGER CHECK(cache_write_tokens>=0),
    output_tokens INTEGER CHECK(output_tokens>=0),
    finished_at INTEGER NOT NULL,
    status TEXT NOT NULL CHECK(length(status)>0),
    CHECK(status='OK' OR (input_tokens IS NULL AND cache_read_tokens IS NULL
        AND cache_write_tokens IS NULL AND output_tokens IS NULL))
);

CREATE TABLE model_replies (
    id TEXT PRIMARY KEY NOT NULL,
    executor_turn_id TEXT UNIQUE REFERENCES executor_turns(id),
    verifier_turn_id TEXT UNIQUE REFERENCES verifier_turns(id),
    curator_turn_id TEXT UNIQUE REFERENCES curator_turns(id),
    attempt_id TEXT NOT NULL UNIQUE,
    attempt_purpose TEXT GENERATED ALWAYS AS (
        CASE WHEN executor_turn_id IS NOT NULL THEN 'EXECUTOR'
             WHEN verifier_turn_id IS NOT NULL THEN 'VERIFIER' ELSE 'CURATOR' END
    ) VIRTUAL,
    attempt_request_id TEXT GENERATED ALWAYS AS (
        coalesce(executor_turn_id,verifier_turn_id,curator_turn_id)
    ) VIRTUAL,
    content_blocks TEXT NOT NULL,
    evidence_sequence INTEGER NOT NULL UNIQUE,
    input_tokens INTEGER CHECK(input_tokens>=0),
    committed_at INTEGER NOT NULL,
    CHECK((executor_turn_id IS NOT NULL)+(verifier_turn_id IS NOT NULL)+(curator_turn_id IS NOT NULL)=1),
    FOREIGN KEY(attempt_id,attempt_purpose,attempt_request_id)
        REFERENCES model_attempts(attempt_id,purpose,request_id)
);

CREATE TABLE agent_tool_calls (
    id TEXT PRIMARY KEY NOT NULL,
    model_reply_id TEXT NOT NULL REFERENCES model_replies(id),
    block_index INTEGER NOT NULL CHECK(block_index>=0),
    provider_call_id TEXT NOT NULL,
    tool_name TEXT NOT NULL,
    arguments_json TEXT NOT NULL,
    UNIQUE(model_reply_id,block_index)
);

CREATE TABLE agent_tool_approvals (
    tool_call_id TEXT PRIMARY KEY NOT NULL REFERENCES agent_tool_calls(id),
    network_targets TEXT NOT NULL,
    requested_at INTEGER NOT NULL,
    decision TEXT CHECK(decision IN ('APPROVED','DENIED')),
    decided_at INTEGER,
    CHECK((decision IS NULL)=(decided_at IS NULL))
);

CREATE TABLE directory_grants (
    id TEXT PRIMARY KEY REFERENCES agent_tool_calls(id),
    task_id TEXT NOT NULL REFERENCES tasks(id),
    root TEXT NOT NULL,
    identity TEXT NOT NULL,
    task_wide INTEGER NOT NULL CHECK(task_wide IN (0,1)),
    revoked_at INTEGER
);

CREATE INDEX directory_grants_task ON directory_grants(task_id) WHERE task_wide=1 AND revoked_at IS NULL;

CREATE TABLE external_workspace_calls (
    call_id TEXT PRIMARY KEY REFERENCES agent_tool_calls(id),
    run_id TEXT NOT NULL REFERENCES executor_runs(id),
    task_id TEXT NOT NULL REFERENCES tasks(id),
    requested TEXT NOT NULL,
    identity TEXT NOT NULL,
    worktree TEXT,
    tree_identity TEXT,
    grant_id TEXT REFERENCES directory_grants(id),
    choice TEXT
);

CREATE TABLE sandbox_registrations (
    external_tool_call_id TEXT REFERENCES external_workspace_calls(call_id),
    id TEXT PRIMARY KEY NOT NULL,
    executor_run_id TEXT REFERENCES executor_runs(id),
    verifier_run_id TEXT REFERENCES verifier_runs(id),
    execution_id TEXT NOT NULL,
    container_name TEXT NOT NULL UNIQUE,
    image_identity TEXT NOT NULL,
    network_tool_call_id TEXT REFERENCES agent_tool_calls(id),
    working_directory TEXT NOT NULL,
    cache_mounts TEXT NOT NULL,
    network_targets TEXT NOT NULL,
    registered_at INTEGER NOT NULL,
    CHECK((executor_run_id IS NOT NULL)+(verifier_run_id IS NOT NULL)=1)
);

CREATE TABLE agent_tool_attempts (
    tool_call_id TEXT NOT NULL REFERENCES agent_tool_calls(id),
    attempt_no INTEGER NOT NULL CHECK(attempt_no>0),
    sandbox_id TEXT REFERENCES sandbox_registrations(id),
    started_at INTEGER NOT NULL,
    finished_at INTEGER,
    outcome TEXT CHECK(outcome IN ('SUCCESS','FAILURE','TIMEOUT','INTERRUPTED','OUTCOME_UNKNOWN')),
    outcome_reason TEXT,
    PRIMARY KEY(tool_call_id,attempt_no),
    CHECK((finished_at IS NULL)=(outcome IS NULL))
);

CREATE TABLE file_edit_intents (
    tool_call_id TEXT PRIMARY KEY NOT NULL REFERENCES agent_tool_calls(id),
    path TEXT NOT NULL,
    original_sha256 TEXT NOT NULL,
    result_sha256 TEXT NOT NULL
);

CREATE TABLE agent_tool_results (
    tool_call_id TEXT PRIMARY KEY NOT NULL REFERENCES agent_tool_calls(id),
    status TEXT NOT NULL CHECK(status IN ('SUCCESS','FAILURE','OUTCOME_UNKNOWN','NOT_EXECUTED')),
    source TEXT NOT NULL CHECK(source IN ('WORKER','HARNESS','RECONCILIATION')),
    output TEXT NOT NULL,
    evidence TEXT,
    exit_code INTEGER,
    evidence_sequence INTEGER NOT NULL UNIQUE,
    committed_at INTEGER NOT NULL,
    CHECK(status NOT IN ('OUTCOME_UNKNOWN','NOT_EXECUTED') OR source='HARNESS'),
    CHECK(source<>'RECONCILIATION' OR evidence IS NOT NULL)
);

CREATE TABLE session_input_messages (
    id TEXT PRIMARY KEY NOT NULL,
    session_id TEXT NOT NULL REFERENCES sessions(id),
    original_executor_run_id TEXT NOT NULL,
    included_executor_turn_id TEXT REFERENCES executor_turns(id),
    message_no INTEGER NOT NULL CHECK(message_no>0),
    source TEXT NOT NULL CHECK(source IN ('USER','HARNESS')),
    body TEXT NOT NULL,
    goal_revision INTEGER CHECK(goal_revision>0),
    goal_body TEXT,
    client_request_id TEXT,
    evidence_sequence INTEGER NOT NULL UNIQUE,
    UNIQUE(session_id,message_no),
    FOREIGN KEY(original_executor_run_id,session_id) REFERENCES executor_runs(id,session_id),
    CHECK((source='USER')=(client_request_id IS NOT NULL)),
    CHECK((goal_revision IS NULL)=(goal_body IS NULL)),
    CHECK(goal_revision IS NULL OR source='USER')
);

CREATE UNIQUE INDEX session_input_messages_client_request ON session_input_messages(session_id,client_request_id) WHERE client_request_id IS NOT NULL;

CREATE UNIQUE INDEX session_input_messages_run_goal ON session_input_messages(original_executor_run_id,goal_revision)
    WHERE goal_revision IS NOT NULL;

CREATE TABLE verifier_reports (
    verifier_run_id TEXT PRIMARY KEY NOT NULL REFERENCES verifier_runs(id),
    passed INTEGER NOT NULL CHECK(passed IN (0,1)),
    summary TEXT NOT NULL,
    evidence TEXT NOT NULL,
    evidence_sequence INTEGER NOT NULL UNIQUE,
    committed_at INTEGER NOT NULL
);

CREATE TABLE context_compaction_summaries (
    id INTEGER PRIMARY KEY,
    session_id TEXT UNIQUE REFERENCES sessions(id),
    verifier_run_id TEXT UNIQUE REFERENCES verifier_runs(id),
    covered_through_executor_turn_id TEXT REFERENCES executor_turns(id),
    covered_through_verifier_turn_id TEXT,
    summary_text TEXT NOT NULL,
    appendix_json TEXT NOT NULL,
    FOREIGN KEY(covered_through_verifier_turn_id,verifier_run_id) REFERENCES verifier_turns(id,verifier_run_id),
    CHECK((session_id IS NOT NULL AND covered_through_executor_turn_id IS NOT NULL AND verifier_run_id IS NULL AND covered_through_verifier_turn_id IS NULL) OR (session_id IS NULL AND covered_through_executor_turn_id IS NULL AND verifier_run_id IS NOT NULL AND covered_through_verifier_turn_id IS NOT NULL))
);

CREATE TABLE task_rollout_requests (
    id TEXT PRIMARY KEY NOT NULL,
    task_id TEXT NOT NULL REFERENCES tasks(id),
    session_id TEXT NOT NULL,
    after_evidence_sequence INTEGER NOT NULL,
    through_evidence_sequence INTEGER NOT NULL,
    baseline_version INTEGER NOT NULL,
    topic_budget_tokens INTEGER NOT NULL CHECK(topic_budget_tokens>0),
    completed INTEGER NOT NULL DEFAULT 0 CHECK(completed IN (0,1)),
    completed_version INTEGER,
    created_order INTEGER NOT NULL,
    FOREIGN KEY(session_id,task_id) REFERENCES sessions(id,task_id),
    FOREIGN KEY(task_id,baseline_version) REFERENCES task_versions(task_id,version),
    FOREIGN KEY(task_id,completed_version) REFERENCES task_versions(task_id,version) DEFERRABLE INITIALLY DEFERRED,
    UNIQUE(session_id,after_evidence_sequence,through_evidence_sequence),
    CHECK(0<=after_evidence_sequence AND after_evidence_sequence<through_evidence_sequence),
    CHECK((completed=1)=(completed_version IS NOT NULL))
);

CREATE TABLE task_rollout_summaries (
    request_id TEXT PRIMARY KEY NOT NULL REFERENCES task_rollout_requests(id),
    items TEXT NOT NULL
);

CREATE TABLE task_memory_notes (
    tool_call_id TEXT PRIMARY KEY NOT NULL REFERENCES agent_tool_calls(id),
    task_id TEXT NOT NULL REFERENCES tasks(id),
    session_id TEXT NOT NULL,
    topic TEXT NOT NULL,
    workspace_path TEXT,
    text TEXT NOT NULL,
    evidence_sequences TEXT NOT NULL,
    source_evidence_sequence INTEGER NOT NULL,
    status TEXT NOT NULL DEFAULT 'PENDING' CHECK(status IN ('PENDING','INCORPORATED','REVIEWED')),
    reviewed_version INTEGER,
    created_order INTEGER NOT NULL,
    FOREIGN KEY(session_id,task_id) REFERENCES sessions(id,task_id),
    FOREIGN KEY(task_id,reviewed_version) REFERENCES task_versions(task_id,version),
    CHECK((status='PENDING')=(reviewed_version IS NULL))
);

CREATE TABLE session_replay_entries (
    session_id TEXT NOT NULL REFERENCES sessions(id),
    commit_position INTEGER NOT NULL CHECK(commit_position>0),
    record_kind TEXT NOT NULL,
    record_id TEXT NOT NULL,
    record_json TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    PRIMARY KEY(session_id,commit_position,record_kind,record_id)
);

CREATE TABLE curator_run_replay_entries (
    curator_run_id TEXT NOT NULL REFERENCES curator_runs(id),
    commit_position INTEGER NOT NULL CHECK(commit_position>0),
    record_kind TEXT NOT NULL,
    record_id TEXT NOT NULL,
    record_json TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    PRIMARY KEY(curator_run_id,commit_position,record_kind,record_id)
);

CREATE INDEX executor_runs_queue ON executor_runs(status, accepted_order);

CREATE INDEX verifier_runs_history ON verifier_runs(executor_run_id, created_order);

CREATE INDEX sandbox_registrations_executor ON sandbox_registrations(executor_run_id);

CREATE INDEX sandbox_registrations_verifier ON sandbox_registrations(verifier_run_id);

CREATE INDEX task_rollout_requests_pending ON task_rollout_requests(task_id, completed, created_order);

CREATE INDEX task_memory_notes_pending ON task_memory_notes(task_id, status, created_order);

CREATE TABLE executor_environment_uses (
    registration_id TEXT PRIMARY KEY REFERENCES sandbox_registrations(id),
    physical_id TEXT NOT NULL REFERENCES sandbox_registrations(id),
    generation INTEGER NOT NULL,
    session_id TEXT NOT NULL REFERENCES sessions(id),
    pool_key TEXT NOT NULL,
    definition TEXT NOT NULL,
    docker_id TEXT,
    deadline INTEGER NOT NULL,
    phase TEXT NOT NULL CHECK(phase IN ('PREPARING','ACTIVE','REVOKING','PARKED','RETIRED')),
    parked_at INTEGER,
    retirement_reason TEXT,
    UNIQUE(physical_id,generation)
);

CREATE UNIQUE INDEX executor_environment_current ON executor_environment_uses(pool_key) WHERE phase != 'RETIRED';
