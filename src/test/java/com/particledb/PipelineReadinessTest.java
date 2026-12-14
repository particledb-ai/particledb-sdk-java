package com.particledb;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class PipelineReadinessTest {
    @Test
    void pipelineDefinitionUsesSupportedDdlAndValidatesInputs() {
        String port = System.getenv("PDB_NATIVE_PORT");
        assumeTrue(port != null, "PDB_NATIVE_PORT required");
        try (ParticleDB db = new ParticleDB(Config.builder().host("127.0.0.1").port(Integer.parseInt(port)).build())) {
            long pid = ProcessHandle.current().pid();
            String name = "java_pipeline_" + pid;
            // The server resolves the pipeline's table at CREATE (42P01 for a
            // missing one), so the test owns its table instead of assuming one.
            String table = "java_pipeline_docs_" + pid;
            db.execute("DROP TABLE IF EXISTS " + table);
            db.execute("CREATE TABLE " + table + " (id INT PRIMARY KEY, content TEXT, embedding VECTOR(3))");
            try {
                ParticleDBException missing = assertThrows(ParticleDBException.class,
                        () -> db.rag().createPipeline(name, table + "_missing", "embedding", "content", 5, "vector"));
                assertEquals("42P01", missing.getSqlState(), missing.toString());

                db.rag().createPipeline(name, table, "embedding", "content", 5, "vector");
                db.execute("DROP RAG PIPELINE " + name);
                assertThrows(IllegalArgumentException.class, () -> db.rag().createPipeline("bad; SELECT 1", table, "embedding", "content", 5, "vector"));
                assertThrows(IllegalArgumentException.class, () -> db.rag().createPipeline(name, table, "embedding", "content", 5, "rerank"));
                assertThrows(IllegalArgumentException.class, () -> db.rag().createPipeline(name, table, "embedding", "content", 0, "vector"));
            } finally {
                db.execute("DROP TABLE " + table);
            }
        }
    }
}
