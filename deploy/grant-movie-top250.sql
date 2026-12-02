-- 已有 Query 只读账号的增量列级授权，不创建角色或修改业务表。
-- 执行方式：psql -v query_role=实际只读角色 -f deploy/grant-movie-top250.sql
\set ON_ERROR_STOP on
\if :{?query_role}
BEGIN;
GRANT SELECT (platform, external_key) ON public.movie TO :"query_role";
GRANT SELECT (id, publisher_code, list_key, edition_key, is_deleted) ON public.ranking_list TO :"query_role";
GRANT SELECT (ranking_list_id, creative_work_id, rank, is_deleted) ON public.ranking_list_item TO :"query_role";
GRANT SELECT (id, platform, resource_type, external_key, title, is_deleted) ON public.creative_work TO :"query_role";
COMMIT;
\else
\echo '必须通过 -v query_role=实际只读角色 指定已有 Query 角色'
\quit 1
\endif
