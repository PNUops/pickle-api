package kr.ac.pusan.pickle.proxmox.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * One entry of {@code GET /cluster/resources} (fields we use for placement
 * and reconciliation). {@code vmid}/{@code maxcpu}/{@code tags} are nullable:
 * storage/node entries carry no vmid, and untagged guests omit {@code tags}.
 * {@code cpu} (share of the allotted cores, 0..1), {@code mem} (bytes) and
 * {@code uptime} (seconds) are live values; stopped guests omit or zero them.
 * {@code netin}/{@code netout} are bytes since the guest started.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ClusterResource(
        Integer vmid,
        String name,
        String status,
        String type,
        String node,
        Long maxmem,
        Integer maxcpu,
        Long maxdisk,
        String tags,
        Double cpu,
        Long mem,
        Long uptime,
        Long netin,
        Long netout) {
}
