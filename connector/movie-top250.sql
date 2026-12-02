-- 只返回当前榜单中已完成的作品，同一用户的重复观影记录合并为一条。
SELECT DISTINCT w.id, w.title, i.rank, m.user_id, m.is_deleted
FROM public.ranking_list l
JOIN public.ranking_list_item i ON i.ranking_list_id = l.id AND i.is_deleted = 0
JOIN public.creative_work w ON w.id = i.creative_work_id AND w.is_deleted = 0
    AND w.platform = 'douban' AND w.resource_type = 'movie_subject'
JOIN public.movie m ON m.external_key = w.external_key AND m.platform = 'douban'
    AND m.is_deleted = 0 AND m.status = 'completed'
WHERE l.publisher_code = 'douban' AND l.list_key = 'movie_top250'
    AND l.edition_key = 'current' AND l.is_deleted = 0
