--liquibase formatted sql
--changeset lhaubaum:drop-games-seq
-- leftover of the former sequence id generation, games use auto increment ids
DROP TABLE IF EXISTS games_seq;
