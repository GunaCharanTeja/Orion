package com.orion.emu.fexcore;

import com.orion.emu.R;

import android.content.Context;
import android.widget.ArrayAdapter;
import android.widget.Spinner;

import com.orion.emu.contents.ContentProfile;
import com.orion.emu.contents.ContentsManager;
import com.orion.emu.core.AppUtils;
import com.orion.emu.core.EnvVars;
import com.orion.emu.core.KeyValueSet;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public abstract class FEXCoreManager {
    public static void loadFEXCoreVersion(Context context, ContentsManager contentsManager, Spinner spinner, String fexcoreVersion) {
        String[] originalItems = context.getResources().getStringArray(R.array.fexcore_version_entries);
        List<String> itemList = new ArrayList<>(Arrays.asList(originalItems));
        for (ContentProfile profile : contentsManager.getProfiles(ContentProfile.ContentType.CONTENT_TYPE_FEXCORE)) {
            // Same naming/dedup as Mali: strip the "fexcore-"/"fex-" prefix and skip versions already listed
            String ver = profile.verName != null ? profile.verName : "";
            if (ver.startsWith("fexcore-")) ver = ver.substring("fexcore-".length());
            else if (ver.startsWith("fex-")) ver = ver.substring("fex-".length());
            if (!itemList.contains(ver)) itemList.add(ver);
        }
        spinner.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, itemList));
        AppUtils.setSpinnerSelectionFromValue(spinner, fexcoreVersion);
    }
}
