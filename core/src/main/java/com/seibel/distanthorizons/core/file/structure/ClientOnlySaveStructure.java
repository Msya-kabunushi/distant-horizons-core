/*
 *    This file is part of the Distant Horizons mod
 *    licensed under the GNU LGPL v3 License.
 *
 *    Copyright (C) 2020 James Seibel
 *
 *    This program is free software: you can redistribute it and/or modify
 *    it under the terms of the GNU Lesser General Public License as published by
 *    the Free Software Foundation, version 3.
 *
 *    This program is distributed in the hope that it will be useful,
 *    but WITHOUT ANY WARRANTY; without even the implied warranty of
 *    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *    GNU Lesser General Public License for more details.
 *
 *    You should have received a copy of the GNU Lesser General Public License
 *    along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.seibel.distanthorizons.core.file.structure;

import com.google.common.net.PercentEscaper;
import com.seibel.distanthorizons.api.interfaces.override.levelHandling.IDhApiSaveStructure;
import com.seibel.distanthorizons.core.dependencyInjection.SingletonInjector;
import com.seibel.distanthorizons.core.config.Config;
import com.seibel.distanthorizons.api.enums.config.EDhApiServerFolderNameMode;
import com.seibel.distanthorizons.core.level.IServerKeyedClientLevel;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import com.seibel.distanthorizons.core.util.objects.ParsedIp;
import com.seibel.distanthorizons.core.wrapperInterfaces.minecraft.IMinecraftClientWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.minecraft.IMinecraftSharedWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.ILevelWrapper;
import com.seibel.distanthorizons.coreapi.DependencyInjection.OverrideInjector;
import com.seibel.distanthorizons.coreapi.util.StringUtil;
import com.seibel.distanthorizons.core.logging.DhLogger;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Designed for the Client_Only environment.
 */
public class ClientOnlySaveStructure implements ISaveStructure
{
	public static final String SERVER_DATA_FOLDER_NAME = "Distant_Horizons_server_data";
	public static final String REPLAY_SERVER_FOLDER_NAME = "REPLAY";
	public static final String INVALID_FILE_CHARACTERS_REGEX = "[\\\\/:*?\"<>|]";
	
	private static final DhLogger LOGGER = new DhLoggerBuilder().build();
	
	private static final IMinecraftClientWrapper MC_CLIENT = SingletonInjector.INSTANCE.get(IMinecraftClientWrapper.class);
	private static final IMinecraftSharedWrapper MC_SHARED = SingletonInjector.INSTANCE.get(IMinecraftSharedWrapper.class);
	
	
	private final ConcurrentHashMap<ILevelWrapper, File> levelWrapperToFileMap = new ConcurrentHashMap<>();
	
	/**
	 * kabu.21: リプレイ中に受け取った level key（ディメンション → キー）。
	 * ReplayMod は動画の書き出しや時間の巻き戻しでリプレイを早送りで読み直し、そのとき鍵の通知が
	 * DH の準備より先に流れて取りこぼす。鍵の無いワールドでも、同じリプレイで前に受け取った鍵のフォルダを使う。
	 * 本物のサーバーにつないだら消す。
	 */
	private static final ConcurrentHashMap<String, String> REPLAY_LEVEL_KEYS = new ConcurrentHashMap<>();
	
	public static void rememberReplayLevelKey(String dimensionName, String serverKey, String levelKey)
	{
		if (!MC_CLIENT.connectedToReplay())
		{
			REPLAY_LEVEL_KEYS.clear();
			return;
		}
		if (serverKey.isEmpty())
		{
			REPLAY_LEVEL_KEYS.put(dimensionName, levelKey);
		}
	}
	
	
	
	//=============//
	// constructor //
	//=============//
	
	public ClientOnlySaveStructure() { }
	
	
	
	//================//
	// folder methods //
	//================//
	
	@Override
	public File getSaveFolder(ILevelWrapper levelWrapper)
	{
		return this.levelWrapperToFileMap.computeIfAbsent(levelWrapper, (newLevelWrapper) ->
		{
			File saveFolder;
			
			// Use the server provided key if one was provided
			if (newLevelWrapper instanceof IServerKeyedClientLevel)
			{
				IServerKeyedClientLevel keyedClientLevel = (IServerKeyedClientLevel) newLevelWrapper;
				LOGGER.info("Loading level [" + newLevelWrapper.getDhIdentifier() + "] with key: [" + keyedClientLevel.getServerLevelKey() + "].");
				
				String serverKey = keyedClientLevel.getServerKey();
				if (serverKey.isEmpty())
				{
					serverKey = getServerFolderName();
				}
				
				// This world was identified by the server directly, so we can know for sure which folder to use.				
				saveFolder = getSaveFolderByLevelId(serverKey, keyedClientLevel.getServerLevelKey());
				
				// kabu.21: リプレイでも、録画したサーバーで貯めた LOD を見られるように、
				// 同じ level key のフォルダから REPLAY 側へ写す（元のフォルダには書き込まない）
				if (MC_CLIENT.connectedToReplay() && REPLAY_SERVER_FOLDER_NAME.equals(serverKey))
				{
					seedReplayFolder(saveFolder, keyedClientLevel.getServerLevelKey());
				}
			}
			else if (MC_CLIENT.connectedToReplay() && REPLAY_LEVEL_KEYS.containsKey(newLevelWrapper.getDimensionName()))
			{
				// kabu.21: 鍵を取りこぼしたリプレイの読み直し。前に受け取った鍵のフォルダを使う
				String levelKey = REPLAY_LEVEL_KEYS.get(newLevelWrapper.getDimensionName());
				LOGGER.info("Replay: level key was not received again, reusing [" + levelKey + "] for [" + newLevelWrapper.getDimensionName() + "].");
				saveFolder = getSaveFolderByLevelId(REPLAY_SERVER_FOLDER_NAME, levelKey);
				seedReplayFolder(saveFolder, levelKey);
			}
			else
			{
				// get the default folder
				saveFolder = getSaveFolderByLevelId(getServerFolderName(), levelWrapper.getDhIdentifier());
			}
			
			// Allow API users to override the save folder
			IDhApiSaveStructure saveStructureOverride = OverrideInjector.INSTANCE.get(IDhApiSaveStructure.class);
			if (saveStructureOverride != null)
			{
				File overrideFile = saveStructureOverride.overrideFilePath(saveFolder, newLevelWrapper);
				if (overrideFile != null)
				{
					LOGGER.info("Save folder overridden from ["+saveFolder.getPath()+"] -> ["+overrideFile.getPath()+"].");
					saveFolder = overrideFile;
				}
			}
			
			return saveFolder;
		});
	}
	
	@Override
	public File getPre23SaveFolder(ILevelWrapper levelWrapper)
	{
		// Allow API users to override the save folder
		IDhApiSaveStructure saveStructureOverride = OverrideInjector.INSTANCE.get(IDhApiSaveStructure.class);
		if (saveStructureOverride != null)
		{
			return this.getSaveFolder(levelWrapper);
		}
		
		return getSaveFolderByLevelId(getServerFolderName(), levelWrapper.getDimensionType().getName());
	}
	
	
	
	//================//
	// helper methods //
	//================//
	
	/** Returns true if the given folder holds valid Lod Dimension data */
	private static ArrayList<File> getValidDhDimensionFolders(File potentialFolder)
	{
		ArrayList<File> subDimSaveFolders = new ArrayList<>();
		
		if (!potentialFolder.isDirectory())
		{
			// a valid level folder needs to be a folder
			return subDimSaveFolders;
		}
		
		
		File[] potentialLevelFolders = potentialFolder.listFiles();
		if (potentialLevelFolders != null)
		{
			// check each level folder
			for (File potentialFile : potentialLevelFolders)
			{
				if (potentialFile.isDirectory())
				{
					// check if this is a valid DH level folder
					File[] dataFolders = potentialFile.listFiles();
					if (dataFolders != null)
					{
						boolean isValidDhLevelFolder = false;
						for (File dataFolder : dataFolders)
						{
							// look for the DH database file
							if (dataFolder.getName().equalsIgnoreCase(ISaveStructure.DATABASE_NAME))
							{
								isValidDhLevelFolder = true;
								break;
							}
						}
						
						if (isValidDhLevelFolder)
						{
							subDimSaveFolders.add(potentialFile);
						}
					}
				}
			}
		}
		
		return subDimSaveFolders;
	}
	
	
	/**
	 * kabu.21: リプレイの保存先が空か古ければ、ほかのサーバーのフォルダのうち
	 * 同じ level key で DB がいちばん新しいものを丸ごと写す。
	 * リプレイ中に作られる LOD は写した先にだけ書かれ、元の（本番で使う）DB は変わらない。
	 */
	private static void seedReplayFolder(File replayFolder, String levelKey)
	{
		try
		{
			File serverDataRoot = new File(MC_SHARED.getInstallationDirectory(), SERVER_DATA_FOLDER_NAME);
			File[] serverFolders = serverDataRoot.listFiles(File::isDirectory);
			if (serverFolders == null)
			{
				return;
			}
			
			String levelFolderName = levelKey.replaceAll(":", "@@");
			File newestSource = null;
			long newestTime = 0;
			for (File serverFolder : serverFolders)
			{
				if (serverFolder.getName().equals(REPLAY_SERVER_FOLDER_NAME))
				{
					continue;
				}
				File database = new File(new File(serverFolder, levelFolderName), ISaveStructure.DATABASE_NAME);
				long time = lastWriteTime(database);
				if (database.isFile() && time > newestTime)
				{
					newestSource = database.getParentFile();
					newestTime = time;
				}
			}
			if (newestSource == null)
			{
				LOGGER.info("Replay: no saved LODs found for level key [" + levelKey + "], starting empty.");
				return;
			}
			
			File replayDatabase = new File(replayFolder, ISaveStructure.DATABASE_NAME);
			if (replayDatabase.isFile() && lastWriteTime(replayDatabase) >= newestTime)
			{
				LOGGER.info("Replay: LODs for [" + levelKey + "] are already copied from [" + newestSource.getPath() + "].");
				return;
			}
			
			replayFolder.mkdirs();
			// 前に写した DB の WAL などが残っていると新しい DB と混ざるので消してから写す
			File[] oldFiles = replayFolder.listFiles(File::isFile);
			if (oldFiles != null)
			{
				for (File oldFile : oldFiles)
				{
					if (oldFile.getName().startsWith(ISaveStructure.DATABASE_NAME))
					{
						Files.deleteIfExists(oldFile.toPath());
					}
				}
			}
			File[] sourceFiles = newestSource.listFiles(File::isFile);
			if (sourceFiles != null)
			{
				for (File sourceFile : sourceFiles)
				{
					if (sourceFile.getName().startsWith(ISaveStructure.DATABASE_NAME))
					{
						Files.copy(sourceFile.toPath(), new File(replayFolder, sourceFile.getName()).toPath(), StandardCopyOption.REPLACE_EXISTING);
					}
				}
			}
			// 写した時刻ではなく元の時刻にそろえ、元が更新されたら次のリプレイで写し直す
			replayDatabase.setLastModified(newestTime);
			LOGGER.info("Replay: copied LODs for [" + levelKey + "] from [" + newestSource.getPath() + "].");
		}
		catch (IOException | RuntimeException e)
		{
			LOGGER.warn("Replay: could not copy saved LODs for [" + levelKey + "]: " + e);
		}
	}
	
	/** DB 本体と WAL のうち新しいほうの更新時刻（WAL にだけ書かれていることがあるため） */
	private static long lastWriteTime(File database)
	{
		File wal = new File(database.getPath() + "-wal");
		return Math.max(database.lastModified(), wal.lastModified());
	}
	
	private static File getSaveFolderByLevelId(String folderName, String dimensionName)
	{
		String path = MC_SHARED.getInstallationDirectory().getPath() + File.separatorChar
				+ SERVER_DATA_FOLDER_NAME + File.separatorChar
				+ folderName + File.separatorChar
				+ dimensionName.replaceAll(":", "@@");
		
		return new File(path);
	}
	
	/** Generated from the server the client is currently connected to. */
	private static String getServerFolderName()
	{
		// if connected to a replay we won't have any server info
		// use the dedicated replay server folder
		if (MC_CLIENT.connectedToReplay())
		{
			return REPLAY_SERVER_FOLDER_NAME;
		}
		
		
		// parse the current server's IP
		ParsedIp parsedIp = new ParsedIp(MC_CLIENT.getCurrentServerIp());
		String serverIpCleaned = parsedIp.ip.replaceAll(INVALID_FILE_CHARACTERS_REGEX, "");
		String serverPortCleaned = parsedIp.port != null ? parsedIp.port.replaceAll(INVALID_FILE_CHARACTERS_REGEX, "") : "";
		
		
		// determine the auto folder name format
		EDhApiServerFolderNameMode folderNameMode = Config.Client.Advanced.Multiplayer.serverFolderNameMode.get();
		String serverName = MC_CLIENT.getCurrentServerName().replaceAll(INVALID_FILE_CHARACTERS_REGEX, "");
		String serverMcVersion = MC_CLIENT.getCurrentServerVersion().replaceAll(INVALID_FILE_CHARACTERS_REGEX, "");
		
		
		// generate the folder name
		String folderName;
		switch (folderNameMode)
		{
			default:
			case NAME_ONLY:
				folderName = serverName;
				break;
			case IP_ONLY:
				folderName = serverIpCleaned;
				break;
			
			case NAME_IP:
				folderName = serverName + ", IP " + serverIpCleaned;
				break;
			case NAME_IP_PORT:
				folderName = serverName + ", IP " + serverIpCleaned + (serverPortCleaned.length() != 0 ? ("-" + serverPortCleaned) : "");
				break;
			case NAME_IP_PORT_MC_VERSION:
				folderName = serverName + ", IP " + serverIpCleaned + (serverPortCleaned.length() != 0 ? ("-" + serverPortCleaned) : "") + ", GameVersion " + serverMcVersion;
				break;
		}
		
		// PercentEscaper makes the characters all part of the standard alphameric character set
		// This fixes some issues when the server is named something in other languages
		return new PercentEscaper("", true).escape(folderName);
	}
	
	
	
	//==================//
	// override methods //
	//==================//
	
	@Override
	public void close() {  }
	
	@Override
	public String toString() { return "[" + this.getClass().getSimpleName() + "@(" + StringUtil.join(";", this.levelWrapperToFileMap.values()) + ")]"; }
	
}
