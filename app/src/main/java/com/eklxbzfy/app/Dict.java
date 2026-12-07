package com.eklxbzfy.app;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/** 离线词典：ECDICT 词库（assets/ecdict.db），首次启动复制到私有目录 */
public class Dict {

	public static class Entry {
		public String word = "";
		public String phonetic = "";
		public String translation = "";
		public String definition = "";
	}

	private final SQLiteDatabase db;

	public Dict(Context c) {
		SQLiteDatabase d = null;
		try {
			File f = new File(c.getFilesDir(), "ecdict.db");
			if (!f.exists() || f.length() < 1024) {
				InputStream in = c.getAssets().open("ecdict.db");
				FileOutputStream out = new FileOutputStream(f);
				byte[] buf = new byte[1 << 16];
				int n;
				while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
				out.close();
				in.close();
			}
			d = SQLiteDatabase.openDatabase(f.getAbsolutePath(), null,
					SQLiteDatabase.OPEN_READONLY);
		} catch (Throwable ignored) {
		}
		db = d;
	}

	public boolean ready() {
		return db != null;
	}

	public Entry lookup(String word) {
		if (db == null || word == null) return null;
		String w = word.trim();
		if (w.isEmpty()) return null;
		Cursor cur = null;
		try {
			cur = db.rawQuery(
					"SELECT word, phonetic, translation, definition FROM stardict " +
					"WHERE word = ? COLLATE NOCASE LIMIT 1", new String[]{w});
			if (cur.moveToFirst()) return read(cur);
			cur.close();
			cur = db.rawQuery(
					"SELECT word, phonetic, translation, definition FROM stardict " +
					"WHERE word LIKE ? COLLATE NOCASE ORDER BY freq DESC LIMIT 1",
					new String[]{w + "%"});
			if (cur.moveToFirst()) return read(cur);
		} catch (Throwable ignored) {
		} finally {
			if (cur != null) cur.close();
		}
		return null;
	}

	private Entry read(Cursor c) {
		Entry e = new Entry();
		e.word = nz(c.getString(0));
		e.phonetic = nz(c.getString(1));
		e.translation = nz(c.getString(2)).replace("\\n", "\n");
		e.definition = nz(c.getString(3)).replace("\\n", "\n");
		return e;
	}

	private static String nz(String s) {
		return s == null ? "" : s;
	}

	public void close() {
		try {
			if (db != null) db.close();
		} catch (Throwable ignored) {
		}
	}
}
