-- 把「数据库默认排序规则」也统一到 utf8mb4_0900_ai_ci。
--
-- V9 只修了已经建错的 translate_task。库本身的默认值还是 utf8mb4_general_ci，
-- 意味着以后任何人（或任何新迁移）建表时只要没显式写 COLLATE，就会再生成一张
-- general_ci 的表，下一次 JOIN 又报 Illegal mix of collations。
--
-- ALTER DATABASE 只影响「之后新建」的表和列，不改已有表的数据，也不会重建任何表，
-- 所以可以在服务运行时执行。
ALTER DATABASE videomind
    CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
