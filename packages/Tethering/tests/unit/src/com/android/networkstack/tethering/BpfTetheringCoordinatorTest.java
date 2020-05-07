/*
 * Copyright (C) 2020 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.networkstack.tethering;

import static android.net.NetworkStats.DEFAULT_NETWORK_NO;
import static android.net.NetworkStats.METERED_NO;
import static android.net.NetworkStats.ROAMING_NO;
import static android.net.NetworkStats.SET_DEFAULT;
import static android.net.NetworkStats.TAG_NONE;
import static android.net.NetworkStats.UID_ALL;
import static android.net.NetworkStats.UID_TETHERING;

import static com.android.networkstack.tethering.BpfTetheringCoordinator
        .DEFAULT_PERFORM_POLL_INTERVAL_MS;
import static com.android.testutils.NetworkStatsUtilsKt.orderInsensitiveEquals;

import static junit.framework.Assert.assertNotNull;

import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Matchers.anyString;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.annotation.NonNull;
import android.app.usage.NetworkStatsManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.net.INetd;
import android.net.NetworkStats;
import android.net.NetworkStats.Entry;
import android.net.TetherStatsParcel;
import android.net.netstats.provider.INetworkStatsProviderCallback;
import android.net.util.SharedLog;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.test.mock.MockContentResolver;

import androidx.test.filters.SmallTest;
import androidx.test.runner.AndroidJUnit4;

import com.android.internal.util.test.FakeSettingsProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.ArrayList;

@RunWith(AndroidJUnit4.class)
@SmallTest
public class BpfTetheringCoordinatorTest {
    private static final long WAIT_FOR_TIMEOUT = 2 * 1000;

    enum StatsType {
        PER_IFACE,
        PER_UID,
    }

    @Mock private ApplicationInfo mApplicationInfo;
    @Mock private Context mContext;
    @Mock private NetworkStatsManager mStatsManager;
    @Mock private INetworkStatsProviderCallback mTetherStatsProviderCb;
    @Mock private INetd mNetd;
    private BpfTetheringCoordinator.BpfTetherStatsProvider mTetherStatsProvider;
    private final ArgumentCaptor<ArrayList> mStringArrayCaptor =
            ArgumentCaptor.forClass(ArrayList.class);
    private MockContentResolver mContentResolver;
    private BpfTetheringCoordinator.Dependencies mDeps =
            new BpfTetheringCoordinator.Dependencies() {
            @Override
            int getPerformPollInterval() {
                return DEFAULT_PERFORM_POLL_INTERVAL_MS;
            }
    };

    @Before public void setUp() {
        MockitoAnnotations.initMocks(this);
        when(mContext.getApplicationInfo()).thenReturn(mApplicationInfo);
        when(mContext.getPackageName()).thenReturn("BpfTetheringCoordinatorTest");
        mContentResolver = new MockContentResolver(mContext);
        mContentResolver.addProvider(Settings.AUTHORITY, new FakeSettingsProvider());
        when(mContext.getContentResolver()).thenReturn(mContentResolver);
        FakeSettingsProvider.clearSettingsProvider();
    }

    @After public void tearDown() throws Exception {
        FakeSettingsProvider.clearSettingsProvider();
    }

    private void setOffloadPollInterval(int interval) {
        mDeps = new BpfTetheringCoordinator.Dependencies() {
            @Override
            int getPerformPollInterval() {
                return interval;
            }
        };
    }

    private void setupFunctioningNetdInterface() throws Exception {
        when(mNetd.tetherOffloadGetStats()).thenReturn(new TetherStatsParcel[0]);
    }

    private BpfTetheringCoordinator makeBpfTetheringCoordinator() throws Exception {
        BpfTetheringCoordinator coordinator = new BpfTetheringCoordinator(
                new Handler(Looper.getMainLooper()), mNetd, mStatsManager, new SharedLog("test"),
                mDeps);
        final ArgumentCaptor<BpfTetheringCoordinator.BpfTetherStatsProvider>
                tetherStatsProviderCaptor =
                ArgumentCaptor.forClass(BpfTetheringCoordinator.BpfTetherStatsProvider.class);
        verify(mStatsManager).registerNetworkStatsProvider(anyString(),
                tetherStatsProviderCaptor.capture());
        mTetherStatsProvider = tetherStatsProviderCaptor.getValue();
        assertNotNull(mTetherStatsProvider);
        mTetherStatsProvider.setProviderCallbackBinder(mTetherStatsProviderCb);
        return coordinator;
    }

    private static @NonNull Entry buildTestEntry(@NonNull StatsType how,
            @NonNull String iface, long rxBytes, long rxPackets, long txBytes, long txPackets) {
        return new Entry(iface, how == StatsType.PER_IFACE ? UID_ALL : UID_TETHERING,
                SET_DEFAULT, TAG_NONE, METERED_NO, ROAMING_NO, DEFAULT_NETWORK_NO, rxBytes,
                rxPackets, txBytes, txPackets, 0L);
    }

    private static @NonNull TetherStatsParcel buildTestTetherStatsParcel(@NonNull Integer ifIndex,
            long rxBytes, long rxPackets, long txBytes, long txPackets) {
        TetherStatsParcel parcel = new TetherStatsParcel();
        parcel.ifIndex = ifIndex;
        parcel.rxBytes = rxBytes;
        parcel.rxPackets = rxPackets;
        parcel.txBytes = txBytes;
        parcel.txPackets = txPackets;
        return parcel;
    }

    @Test
    public void testGetForwardedStats() throws Exception {
        setupFunctioningNetdInterface();
        setOffloadPollInterval(0);  // speed up the update interval.

        final BpfTetheringCoordinator offload = makeBpfTetheringCoordinator();
        offload.start();

        final String wlanIface = "wlan0";
        final Integer wlanIfindex = 100;
        final String mobileIface = "rmnet_data0";
        final Integer mobileIfindex = 101;

        // Add interface name to lookup table.
        offload.addUpstreamNameToLookupTable(wlanIfindex, wlanIface);
        offload.addUpstreamNameToLookupTable(mobileIfindex, mobileIface);

        // Setup the tether stats of wlan and mobile interface.
        // TODO: Check if it causes flaky test because tether stats update is running in a thread.
        TetherStatsParcel[] tetherStatsList = new TetherStatsParcel[2];
        tetherStatsList[0] = buildTestTetherStatsParcel(wlanIfindex, 1000, 100, 2000, 200);
        tetherStatsList[1] = buildTestTetherStatsParcel(mobileIfindex, 3000, 300, 4000, 400);
        when(mNetd.tetherOffloadGetStats()).thenReturn(tetherStatsList);
        Thread.sleep(100);  // TODO: Must remove this workaround for flaky test.

        final NetworkStats expectedIfaceStats = new NetworkStats(0L, 2)
                .addEntry(buildTestEntry(StatsType.PER_IFACE, wlanIface, 1000, 100, 2000, 200))
                .addEntry(buildTestEntry(StatsType.PER_IFACE, mobileIface, 3000, 300, 4000, 400));

        final NetworkStats expectedUidStats = new NetworkStats(0L, 2)
                .addEntry(buildTestEntry(StatsType.PER_UID, wlanIface, 1000, 100, 2000, 200))
                .addEntry(buildTestEntry(StatsType.PER_UID, mobileIface, 3000, 300, 4000, 400));

        final ArgumentCaptor<NetworkStats> ifaceStatsCaptor = ArgumentCaptor.forClass(
                NetworkStats.class);
        final ArgumentCaptor<NetworkStats> uidStatsCaptor = ArgumentCaptor.forClass(
                NetworkStats.class);

        // Force pushing stats update to verify the stats reported.
        mTetherStatsProvider.pushTetherStats();
        verify(mTetherStatsProviderCb, times(1))
                .notifyStatsUpdated(anyInt(), ifaceStatsCaptor.capture(), uidStatsCaptor.capture());
        assertTrue(orderInsensitiveEquals(expectedIfaceStats, ifaceStatsCaptor.getValue()));
        assertTrue(orderInsensitiveEquals(expectedUidStats, uidStatsCaptor.getValue()));

        // The tether stats of mobile interface are accumulated.
        // TODO: Check if it causes flaky test because tether stats update is running in a thread.
        TetherStatsParcel[] tetherStatsListAccu = new TetherStatsParcel[2];
        tetherStatsListAccu[0] = buildTestTetherStatsParcel(wlanIfindex, 1000, 100, 2000, 200);
        tetherStatsListAccu[1] = buildTestTetherStatsParcel(mobileIfindex, 3010, 320, 4030, 440);
        when(mNetd.tetherOffloadGetStats()).thenReturn(tetherStatsListAccu);
        Thread.sleep(100);  // TODO: Must remove this workaround for flaky test.

        // Verify that only diff of stats is reported.
        reset(mTetherStatsProviderCb);
        mTetherStatsProvider.pushTetherStats();
        final NetworkStats expectedIfaceStatsDiff = new NetworkStats(0L, 2)
                .addEntry(buildTestEntry(StatsType.PER_IFACE, wlanIface, 0, 0, 0, 0))
                .addEntry(buildTestEntry(StatsType.PER_IFACE, mobileIface, 10, 20, 30, 40));

        final NetworkStats expectedUidStatsDiff = new NetworkStats(0L, 2)
                .addEntry(buildTestEntry(StatsType.PER_UID, wlanIface, 0, 0, 0, 0))
                .addEntry(buildTestEntry(StatsType.PER_UID, mobileIface, 10, 20, 30, 40));

        verify(mTetherStatsProviderCb, times(1))
                .notifyStatsUpdated(anyInt(), ifaceStatsCaptor.capture(), uidStatsCaptor.capture());
        assertTrue(orderInsensitiveEquals(expectedIfaceStatsDiff, ifaceStatsCaptor.getValue()));
        assertTrue(orderInsensitiveEquals(expectedUidStatsDiff, uidStatsCaptor.getValue()));
    }
}
