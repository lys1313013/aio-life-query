-- 按当前记录解析同域的可见类型，停用项保留历史名称，公共只读项忽略覆盖。
SELECT d.id,
       CASE WHEN d.user_id IS NULL AND d.is_readonly = 0
            THEN COALESCE((SELECT o.dict_label
                           FROM public.user_dict_data o
                           WHERE o.user_id = r.user_id AND o.template_id = d.id
                             AND o.dict_type = d.dict_type AND o.is_deleted = 0
                           ORDER BY o.id DESC LIMIT 1), d.dict_label)
            ELSE d.dict_label END AS name
FROM public.user_dict_data d
WHERE d.id = r.exercise_type_id
  AND d.dict_type = 'exercise_type'
  AND (d.user_id IS NULL OR d.user_id = r.user_id)
  AND d.template_id IS NULL AND d.is_deleted = 0
