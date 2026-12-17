"""The Balanced (df) engine's production passes as the engine builds them (df_context.cc CreatePasses, compile_shaders.py): shared by audit.py (Mali)
and audit_adreno.py. Each: (name, subdir, file, defines, [(spec location, value)])."""
FIN = 15363          # FinalOpts(): 1 | 2 | 1024 | 2048 | 4096 | 8192
FINP = 1 | 1024 | 2048 | 4096 | 8192
PR = 1023            # kProductOpts
PASSES = [
    ("crop", "rc3", "crop.comp", [], []),
    ("down", "df", "df_down.comp", [], [("2", PR)]),
    ("up", "df", "df_up.comp", [], [("2", PR)]),
    ("patch_q8", "df", "df_patch_q.comp", ["ZFG_DF_LANES=8"], [("2", PR)]),
    ("dense", "df", "df_dense.comp", [], [("1", 1), ("2", PR)]),
    ("cam", "df", "df_cam.comp", [], [("2", PR)]),
    ("cut", "df", "df_cut.comp", [], [("2", PR)]),
    ("final f32", "df", "df_final.comp", ["ZFG_DF_IMAGE_OUT=1"], [("1", FIN), ("2", PR)]),
    ("final half", "df", "df_final.comp", ["ZFG_DF_IMAGE_OUT=1", "ZFG_F16=1"], [("1", FIN), ("2", PR)]),
    ("final plain", "df", "df_final.comp", ["ZFG_DF_IMAGE_OUT=1", "ZFG_F16=1"], [("1", FIN & ~2), ("2", PR)]),
    ("final plain f32", "df", "df_final.comp", ["ZFG_DF_IMAGE_OUT=1"], [("1", FIN & ~2), ("2", PR)]),
    ("clist", "df", "df_clist.comp", [], [("2", PR)]),
    ("halo", "df", "df_halo.comp", [], [("2", PR)]),
    ("clean_t", "df", "df_clean_t.comp", ["ZFG_DF_IMAGE_OUT=1"], [("1", 1), ("2", PR)]),
]
