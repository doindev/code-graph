package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Lists the subdirectories of one directory for the repository picker: the same listing the graph page's
 * "Add project" picker shows. Supplied by the server that hosts both pages; DBA has no dependency on it.
 * Result shape: {@code {path, parent?, entries:[{name, path, looksLikeRepo}]}}; a null path means the default start folder.
 */
public interface DirectoryBrowser {
    JsonNode list(String path) throws Exception;
}
