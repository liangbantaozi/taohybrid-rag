package com.yizhaoqi.smartpai.service.chunk;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "file.parsing")
public class ChunkingProperties {

    private int parentTargetSize = 2000;
    private int chunkSize = 512;
    private int overlapSize = 100;
    private int minChunkSize = 100;
    private int retrievalContextMaxParentLength = 2400;
    private int retrievalContextMaxSnippetLength = 1800;
    private int retrievalContextMaxTotalLength = 6000;
    private int retrievalContextMinRetainLength = 120;
    private int retrievalNeighborWindow = 1;

    public int getParentTargetSize() {
        return parentTargetSize;
    }

    public void setParentTargetSize(int parentTargetSize) {
        this.parentTargetSize = parentTargetSize;
    }

    public int getChunkSize() {
        return chunkSize;
    }

    public void setChunkSize(int chunkSize) {
        this.chunkSize = chunkSize;
    }

    public int getOverlapSize() {
        return overlapSize;
    }

    public void setOverlapSize(int overlapSize) {
        this.overlapSize = overlapSize;
    }

    public int getMinChunkSize() {
        return minChunkSize;
    }

    public void setMinChunkSize(int minChunkSize) {
        this.minChunkSize = minChunkSize;
    }

    public int getRetrievalContextMaxParentLength() {
        return retrievalContextMaxParentLength;
    }

    public void setRetrievalContextMaxParentLength(int retrievalContextMaxParentLength) {
        this.retrievalContextMaxParentLength = retrievalContextMaxParentLength;
    }

    public int getRetrievalContextMaxSnippetLength() {
        return retrievalContextMaxSnippetLength;
    }

    public void setRetrievalContextMaxSnippetLength(int retrievalContextMaxSnippetLength) {
        this.retrievalContextMaxSnippetLength = retrievalContextMaxSnippetLength;
    }

    public int getRetrievalContextMaxTotalLength() {
        return retrievalContextMaxTotalLength;
    }

    public void setRetrievalContextMaxTotalLength(int retrievalContextMaxTotalLength) {
        this.retrievalContextMaxTotalLength = retrievalContextMaxTotalLength;
    }

    public int getRetrievalContextMinRetainLength() {
        return retrievalContextMinRetainLength;
    }

    public void setRetrievalContextMinRetainLength(int retrievalContextMinRetainLength) {
        this.retrievalContextMinRetainLength = retrievalContextMinRetainLength;
    }

    public int getRetrievalNeighborWindow() {
        return retrievalNeighborWindow;
    }

    public void setRetrievalNeighborWindow(int retrievalNeighborWindow) {
        this.retrievalNeighborWindow = retrievalNeighborWindow;
    }
}
