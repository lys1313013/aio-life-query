-- 受控只读派生模型：按用户、收入类型、自然月汇总税前收入。
-- 排除逻辑删除；类型名称通过 incomeType 关系筛选，不按名称猜测或重分组业务类型。
SELECT CONCAT(user_id, ':', COALESCE(CAST(income_type_id AS TEXT), 'null'), ':', CAST(month AS TEXT)) AS id,
       user_id, income_type_id, month, monthly_amount, 0 AS is_deleted
FROM (
    SELECT user_id, income_type_id,
           CAST(DATE_TRUNC('month', income_date) AS DATE) AS month,
           SUM(gross_amount) AS monthly_amount
    FROM public.income
    WHERE user_id = CAST(#{userId} AS bigint) AND is_deleted = 0
    GROUP BY user_id, income_type_id, CAST(DATE_TRUNC('month', income_date) AS DATE)
) AS monthly_income
