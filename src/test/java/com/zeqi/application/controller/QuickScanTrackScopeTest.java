package com.zeqi.application.controller;

import com.zeqi.worker.scheduler.BossMonitorScheduler;
import com.zeqi.worker.scheduler.Job51MonitorScheduler;
import com.zeqi.worker.scheduler.LiepinMonitorScheduler;
import com.zeqi.worker.scheduler.ZhilianMonitorScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class QuickScanTrackScopeTest {
    private final BossMonitorScheduler boss = mock(BossMonitorScheduler.class);
    private final LiepinMonitorScheduler liepin = mock(LiepinMonitorScheduler.class);
    private final ZhilianMonitorScheduler zhilian = mock(ZhilianMonitorScheduler.class);
    private final Job51MonitorScheduler job51 = mock(Job51MonitorScheduler.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        var bossController = new BossController(null, null, boss);
        var liepinController = new LiepinController();
        var zhilianController = new ZhilianController();
        var jobController = new JobController(null, null, null, null);
        ReflectionTestUtils.setField(liepinController, "liepinMonitorScheduler", liepin);
        ReflectionTestUtils.setField(zhilianController, "zhilianMonitorScheduler", zhilian);
        ReflectionTestUtils.setField(jobController, "job51MonitorScheduler", job51);
        mvc = MockMvcBuilders.standaloneSetup(bossController, liepinController, zhilianController, jobController).build();
    }

    @Test
    void invalidExplicitScopesReturnBadRequestBeforeDispatchOnEveryPlatform() throws Exception {
        List<String> invalidBodies = List.of(
                "{\"trackIds\":[]}", "{\"trackIds\":null}", "{\"trackIds\":7}",
                "{\"trackIds\":[7,\"bad\"]}", "{\"trackIds\":[7,1.5]}",
                "{\"trackIds\":[0]}", "{\"trackIds\":[-1]}", "{\"trackIds\":[null]}",
                "{\"trackIds\":[9223372036854775808]}", "{\"trackId\":null}",
                "{\"trackId\":false}", "{\"trackId\":0}"
        );
        for (String platform : List.of("boss", "liepin", "zhilian", "51job")) {
            String path = "/api/" + platform + "/monitor/scan-now";
            for (String body : invalidBodies) {
                mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.success").value(false));
            }
            for (String query : List.of("", "0", "2.5", "bad")) {
                mvc.perform(post(path).queryParam("trackId", query)
                                .contentType(MediaType.APPLICATION_JSON).content("{\"trackIds\":[7]}"))
                        .andExpect(status().isBadRequest());
            }
        }
        verifyNoInteractions(boss, liepin, zhilian, job51);
    }

    @Test
    void dispatchesOmittedSingleAndOrderedBatchScopes() throws Exception {
        var accepted = Map.<String, Object>of("success", true);
        when(boss.triggerScanNow(any(), nullable(Long.class), isNull(), eq(false))).thenReturn(accepted);
        when(boss.triggerScanNowForTracks(any(), anyList(), isNull(), eq(false))).thenReturn(accepted);
        String path = "/api/boss/monitor/scan-now";

        mvc.perform(post(path)).andExpect(status().isOk());
        mvc.perform(post(path).queryParam("trackId", "7")).andExpect(status().isOk());
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{\"trackId\":\"5\"}"))
                .andExpect(status().isOk());
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{\"trackIds\":[4,\"2\",4]}"))
                .andExpect(status().isOk());

        verify(boss).triggerScanNow(any(), isNull(), isNull(), eq(false));
        verify(boss).triggerScanNow(any(), eq(7L), isNull(), eq(false));
        verify(boss).triggerScanNow(any(), eq(5L), isNull(), eq(false));
        verify(boss).triggerScanNowForTracks(any(), eq(List.of(4L, 2L)), isNull(), eq(false));
    }
}
