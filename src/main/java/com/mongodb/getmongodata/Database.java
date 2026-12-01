package com.mongodb.getmongodata;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

public class Database {
	
	public Database(String name) {
		this.name = name;
	}

    private String name;
    private boolean shardingEnabled;
    private String primaryShard;
    private long sizeOnDisk;
    private Map<String, Collection> collections = new TreeMap<String, Collection>();
    private DatabaseStats dbStats;
    
    private String replicaSet;

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public long getSizeOnDisk() {
        return sizeOnDisk;
    }

    public void setSizeOnDisk(long sizeOnDisk) {
        this.sizeOnDisk = sizeOnDisk;
    }

    public void addCollection(Collection collection) {
    	String ns = collection.getNamespace().getNamespace();
    	
    	
    	if (! collections.containsKey(collection.getName())) {
    		collections.put(collection.getName(), collection);
    	}
        
        if (ns.equals("core.a_t_s_note")) {
    		System.out.println();
    	}
    }
    
    public Double getTotalIndexBytesInCache() {
    	Double total = 0.0;
    	for (Collection c : collections.values()) {
    		
    		for (Index ix : c.getIndexes().values()) {
    			if (ix.getBytesInCache() != null) {
    				total += ix.getBytesInCache()/BaseCollectionStats.ONE_GB;
    			}
    		}
    	}
    	return total;
    }
    
    public Double getTotalDataBytesInCache() {
    	Double total = 0.0;
    	for (Collection c : collections.values()) {
    		CollectionStats cs = c.getCollectionStats();
    		if (cs != null) {
    			total += cs.getBytesInCacheGb();
    		}
    		
    	}
    	return total;
    }
    
    public java.util.Collection<Collection> getCollections() {
        return collections.values();
        
    }
    
    public Collection getCollection(String name) {
        return collections.get(name);
    }

    public DatabaseStats getDbStats() {
        return dbStats;
    }

    public void setDbStats(DatabaseStats dbStats) {
        this.dbStats = dbStats;
    }

    public String getPrimaryShard() {
        return primaryShard;
    }

    public void setPrimaryShard(String primaryShard) {
        this.primaryShard = primaryShard;
    }

    public boolean isShardingEnabled() {
        return shardingEnabled;
    }

    public void setShardingEnabled(boolean shardingEnabled) {
        this.shardingEnabled = shardingEnabled;
    }

    public String getReplicaSet() {
        return replicaSet;
    }

    public void setReplicaSet(String replicaSet) {
        this.replicaSet = replicaSet;
    }

    /**
     * Get all unique shard names from collections in this database,
     * sorted in natural numeric order (e.g., shard0, shard1, shard2, shard10)
     */
    public List<String> getSortedShardNames() {
        Set<String> shardNamesSet = new TreeSet<>(new Comparator<String>() {
            @Override
            public int compare(String s1, String s2) {
                // Extract numeric suffix for proper numeric sorting
                return compareNatural(s1, s2);
            }

            private int compareNatural(String s1, String s2) {
                // Split into prefix and numeric parts
                String prefix1 = s1.replaceAll("\\d+$", "");
                String prefix2 = s2.replaceAll("\\d+$", "");

                // Compare prefixes first
                int prefixCompare = prefix1.compareTo(prefix2);
                if (prefixCompare != 0) {
                    return prefixCompare;
                }

                // Extract and compare numeric parts
                String num1Str = s1.substring(prefix1.length());
                String num2Str = s2.substring(prefix2.length());

                if (num1Str.isEmpty() && num2Str.isEmpty()) {
                    return 0;
                }
                if (num1Str.isEmpty()) {
                    return -1;
                }
                if (num2Str.isEmpty()) {
                    return 1;
                }

                try {
                    int num1 = Integer.parseInt(num1Str);
                    int num2 = Integer.parseInt(num2Str);
                    return Integer.compare(num1, num2);
                } catch (NumberFormatException e) {
                    // Fallback to string comparison
                    return s1.compareTo(s2);
                }
            }
        });

        // Collect shard names from all collections
        for (Collection coll : collections.values()) {
            CollectionStats collStats = coll.getCollectionStats();
            if (collStats != null && collStats.getShards() != null) {
                shardNamesSet.addAll(collStats.getShards().keySet());
            }
        }

        return new ArrayList<>(shardNamesSet);
    }

}
