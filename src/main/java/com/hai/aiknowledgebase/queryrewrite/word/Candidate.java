package com.hai.aiknowledgebase.queryrewrite.word;

public class Candidate {

    public final String key;
    /** expand=false 时为替换目标词；expand=true 时为追加串 */
    public final String replacement;
    /** true 表示命中后追加，false 表示命中后替换 */
    public final boolean expand;
    public final double confidence;

    public Candidate(String key, String replacement, boolean expand, double confidence) {
        this.key = key;
        this.replacement = replacement;
        this.expand = expand;
        this.confidence = confidence;
    }

}
