// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.search;

import com.yahoo.config.provision.NodeResources;
import com.yahoo.vespa.config.search.core.ProtonConfig;
import com.yahoo.vespa.model.utils.ResourceUtils;

import static com.yahoo.vespa.model.utils.ResourceUtils.MiB;
import static com.yahoo.vespa.model.utils.ResourceUtils.GiB;
import static com.yahoo.vespa.model.utils.ResourceUtils.GB;

import static java.lang.Long.min;
import static java.lang.Long.max;

/**
 * Tuning of proton config for a search node based on the resources on the node.
 *
 * @author Geir Storli
 * @author hmusum
 */
public class NodeResourcesTuning implements ProtonConfig.Producer {

    private final static double SUMMARY_FILE_SIZE_AS_FRACTION_OF_MEMORY = 0.02;
    private final static double SUMMARY_CACHE_SIZE_AS_FRACTION_OF_MEMORY = 0.04;
    private final static double MEMORY_GAIN_AS_FRACTION_OF_MEMORY = 0.08;
    private final static double MIN_MEMORY_PER_FLUSH_THREAD_GB = 11.0;
    private final static double TLS_SIZE_FRACTION = 0.02;
    private final NodeResources resources;
    private final int threadsPerSearch;
    private final int documentTypeCount;
    private final boolean summaryCacheSizePerDocumentType;

    /**
     * @param documentTypeCount number of document types in the content cluster
     * @param summaryCacheSizePerDocumentType whether summary cache memory should be divided between the document types
     */
    public NodeResourcesTuning(NodeResources resources, int threadsPerSearch,
                               int documentTypeCount, boolean summaryCacheSizePerDocumentType) {
        if (documentTypeCount < 0)
            throw new IllegalArgumentException("documentTypeCount must be >= 0, got " + documentTypeCount);
        this.resources = resources;
        this.threadsPerSearch = threadsPerSearch;
        this.documentTypeCount = documentTypeCount;
        this.summaryCacheSizePerDocumentType = summaryCacheSizePerDocumentType;
    }

    @Override
    public void getConfig(ProtonConfig.Builder builder) {
        setHwInfo(builder);
        tuneDiskWriteSpeed(builder);
        tuneRequestThreads(builder);
        tuneDocumentStoreMaxFileSize(builder.summary.log);
        tuneFlushStrategyMemoryLimits(builder.flush.memory);
        tuneFlushStrategyTlsSize(builder.flush.memory);
        tuneFlushConcurrentThreads(builder.flush);
        tuneSummaryReadIo(builder.summary.read);
        tuneSummaryCache(builder.summary.cache);
    }

    /**
     * Sets summary cache size (max bytes) for each document type. The summary cache memory is
     * SUMMARY_CACHE_SIZE_AS_FRACTION_OF_MEMORY of usable memory. If summaryCacheSizePerDocumentType is true,
     * this is divided equally between the document types (rounded up to whole bytes), so that the total
     * summary cache size on the node does not grow with the number of document types.
     * E.g. with 64 GiB usable memory and 4 document types, each document type gets 64 GiB * 0.04 / 4 = 0.64 GiB.
     */
    private void tuneSummaryCache(ProtonConfig.Summary.Cache.Builder builder) {
        long memoryLimitBytes = (long) ((usableMemoryGiB() * SUMMARY_CACHE_SIZE_AS_FRACTION_OF_MEMORY) * GiB);
        int divisor = summaryCacheSizePerDocumentType ? Math.max(1, documentTypeCount) : 1;
        builder.maxbytes((long) Math.ceil((double) memoryLimitBytes / divisor));
    }

    private void setHwInfo(ProtonConfig.Builder builder) {
        builder.hwinfo.disk.shared(true);
        builder.hwinfo.cpu.cores((int)resources.vcpu());
        builder.hwinfo.memory.size((long)(usableMemoryGiB() * GiB));
        builder.hwinfo.disk.size((long)(resources.diskGb() * GB));
    }

    private void tuneDiskWriteSpeed(ProtonConfig.Builder builder) {
        if (resources.diskSpeed() != NodeResources.DiskSpeed.fast) {
            builder.hwinfo.disk.writespeed(40);
        }
    }

    private void tuneDocumentStoreMaxFileSize(ProtonConfig.Summary.Log.Builder builder) {
        long fileSizeBytes = (long) Math.max(256* MiB, usableMemoryGiB()* GiB *SUMMARY_FILE_SIZE_AS_FRACTION_OF_MEMORY);
        builder.maxfilesize(fileSizeBytes);
    }

    private void tuneFlushStrategyMemoryLimits(ProtonConfig.Flush.Memory.Builder builder) {
        long memoryLimitBytes = (long) ((usableMemoryGiB() * MEMORY_GAIN_AS_FRACTION_OF_MEMORY) * GiB);
        builder.maxmemory(memoryLimitBytes);
        builder.each.maxmemory(memoryLimitBytes);
    }

    private void tuneFlushConcurrentThreads(ProtonConfig.Flush.Builder builder) {
        int max_concurrent = 2; // TODO bring slowly up towards 4
        if (usableMemoryGiB() < MIN_MEMORY_PER_FLUSH_THREAD_GB) {
            max_concurrent = 1;
        }
        double min_concurrent_mem = usableMemoryGiB() / MIN_MEMORY_PER_FLUSH_THREAD_GB;
        builder.maxconcurrent(Math.min(max_concurrent, (int)Math.ceil(min_concurrent_mem)));
    }

    private void tuneFlushStrategyTlsSize(ProtonConfig.Flush.Memory.Builder builder) {
        long tlsSizeBytes = (long) ((resources.diskGb() * TLS_SIZE_FRACTION) * GB);
        tlsSizeBytes = max(2* GB, min(tlsSizeBytes, 100 * GB));
        builder.maxtlssize(tlsSizeBytes);
    }

    private void tuneSummaryReadIo(ProtonConfig.Summary.Read.Builder builder) {
        if (resources.diskSpeed() == NodeResources.DiskSpeed.fast) {
            builder.io(ProtonConfig.Summary.Read.Io.DIRECTIO);
        }
    }

    private void tuneRequestThreads(ProtonConfig.Builder builder) {
        int numCores = (int)Math.ceil(resources.vcpu());
        builder.numsearcherthreads(Math.min(((numCores*4 + threadsPerSearch - 1)/threadsPerSearch)*threadsPerSearch, numCores*threadsPerSearch));
        builder.numsummarythreads(numCores);
        builder.numthreadspersearch(threadsPerSearch);
    }

    /** Returns the memory we can expect will be available for the content node processes */
    private double usableMemoryGiB() {
        return ResourceUtils.usableMemoryGiB(resources);
    }

}
