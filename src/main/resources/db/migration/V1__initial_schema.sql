-- The fourteen tables of the database plan.

-- Scope ---------------------------------------------------------------------

create table journal (
    id               bigint generated always as identity primary key,
    portal_path      text not null unique,
    name             text not null,
    issns            text[] not null default '{}',
    knowledge_area   text,
    portal_status    text not null check (portal_status in ('not_marked', 'discontinued', 'suspended')),
    in_study         boolean not null,
    exclusion_reason text,
    checked_on       date not null,
    check (in_study or exclusion_reason is not null)
);

create table issue (
    id              bigint generated always as identity primary key,
    journal_id      bigint not null references journal,
    ojs_number      bigint not null unique,
    title           text,
    listed_articles integer check (listed_articles >= 0),
    checked_on      date not null
);
create index on issue (journal_id);

create table article (
    id             bigint generated always as identity primary key,
    journal_id     bigint not null references journal,
    issue_id       bigint references issue,
    ojs_number     bigint unique,
    kind           text not null default 'unknown'
                   check (kind in ('research', 'editorial', 'review', 'interview', 'translation', 'other', 'unknown')),
    published_year integer,
    year_source    text
);
create index on article (journal_id);
create index on article (issue_id);

-- Collection ----------------------------------------------------------------

create table run (
    id           bigint generated always as identity primary key,
    source       text not null
                 check (source in ('oai', 'article_page', 'pdf', 'crossref', 'openalex', 'doaj', 'orcid', 'doi')),
    started_at   timestamptz not null default now(),
    finished_at  timestamptz,
    code_version text not null,
    ojs_version  text,
    note         text
);

create table request (
    id            bigint generated always as identity primary key,
    run_id        bigint not null references run,
    journal_id    bigint references journal,
    article_id    bigint references article,
    url           text not null,
    status        text not null default 'pending' check (status in ('pending', 'done', 'failed')),
    attempts      integer not null default 0,
    http_status   integer,
    last_tried_at timestamptz,
    error         text,
    unique (run_id, url)
);
create index on request (journal_id);
create index on request (article_id);
comment on column request.url is 'Address requested, without keys or email';

create table raw_document (
    id           bigint generated always as identity primary key,
    request_id     bigint not null references request,
    content_type text not null check (content_type in ('xml', 'json', 'html', 'pdf')),
    content      text,
    file_path    text,
    sha256       text not null check (sha256 ~ '^[0-9a-f]{64}$'),
    received_at  timestamptz not null default now(),
    check (num_nonnulls(content, file_path) = 1)
);
create index on raw_document (request_id);

create function refuse_change() returns trigger language plpgsql as $$
begin
    raise exception 'rows of % are never changed or deleted', tg_table_name;
end $$;

create trigger raw_document_is_permanent
    before update or delete on raw_document
    for each row execute function refuse_change();

create table journal_listing (
    id              bigint generated always as identity primary key,
    journal_id      bigint not null references journal,
    run_id          bigint not null references run,
    raw_document_id bigint not null references raw_document,
    source          text not null,
    is_listed       boolean not null,
    article_count   integer check (article_count >= 0),
    unique (run_id, journal_id, source)
);
create index on journal_listing (journal_id);

-- Descriptions and values ---------------------------------------------------

create table source_record (
    id              bigint generated always as identity primary key,
    raw_document_id bigint not null references raw_document,
    source          text not null
                    check (source in ('oai_dc', 'marcxml', 'page_tags', 'visible_page', 'pdf',
                                      'crossref', 'openalex', 'doaj', 'orcid')),
    external_id     text,
    is_deleted      boolean not null default false,
    article_id      bigint references article,
    matched_by      text
                    check (matched_by in ('ojs_number', 'landing_address', 'doi', 'doi_suffix', 'title_year', 'orcid')),
    match_confirmed boolean not null default false,
    check ((article_id is null) = (matched_by is null))
);
create index on source_record (raw_document_id);
create index on source_record (article_id, source);
create index on source_record (source, external_id);

create table field (
    id          bigint generated always as identity primary key,
    source      text not null,
    name        text not null,
    information text not null,
    available   boolean not null,
    public      boolean not null,
    repeatable  boolean not null,
    is_optional boolean not null,
    unique (source, name)
);
create index on field (information);

create table journal_field (
    id         bigint generated always as identity primary key,
    journal_id bigint not null references journal,
    field_id   bigint not null references field,
    available  boolean not null,
    public     boolean not null,
    checked_on date not null,
    note       text,
    unique (journal_id, field_id)
);

create table field_value (
    id               bigint generated always as identity primary key,
    source_record_id bigint not null references source_record,
    field_id         bigint not null references field,
    language         text,
    author_position  integer,
    position         integer not null default 1,
    value            text not null
);
create index on field_value (source_record_id);
create index on field_value (field_id);

create table reference (
    id               bigint generated always as identity primary key,
    source_record_id bigint not null references source_record,
    position         integer not null,
    text             text,
    doi              text,
    external_id      text,
    unique (source_record_id, position)
);

-- Checks and files ----------------------------------------------------------

create table identifier_check (
    id         bigint generated always as identity primary key,
    article_id bigint not null references article,
    run_id     bigint not null references run,
    kind       text not null check (kind in ('doi', 'orcid', 'pdf_link')),
    identifier text not null,
    result     text not null
               check (result in ('healthy', 'invalid', 'not_registered', 'no_address', 'broken', 'wrong_target',
                                 'belongs_to_someone_else', 'could_not_confirm', 'could_not_check')),
    final_url  text,
    checked_at timestamptz not null default now(),
    note       text
);
create index on identifier_check (article_id);
create index on identifier_check (run_id);

create table pdf_file (
    id              bigint generated always as identity primary key,
    article_id      bigint not null references article,
    raw_document_id bigint not null references raw_document,
    label           text,
    language        text,
    size_bytes      bigint,
    pages           integer,
    declared_pdfa   text,
    valid_pdfa      boolean
);
create index on pdf_file (article_id);
create index on pdf_file (raw_document_id);
