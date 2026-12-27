import React,{useMemo,useState} from 'react';
import {useTasks} from '../store/tasks';
import {Task} from '../ipc/types';
import {findHashtags,splitLabels} from '../lib/hashtags';
import {formatDateShort} from '../lib/calendar';
import {t} from '../i18n';
import './tag-cloud.css';

interface Props {
    onSelectTag: (tag: string) => void;
}

interface TagStat {
    tag: string;
    count: number;
    lastUsed: Date|null;
}

function lastUsedFromTaskId(id: string): Date|null {
    // Текущий формат makeTaskId: "<UTC YYYY_MM_DD_HH_MM_SS>_<16 hex>".
    // Существующие id старого формата "YYYY_MM_DD_HH_MM_SS" хранят локальное время.
    const m=/^(\d{4})_(\d{2})_(\d{2})_(\d{2})_(\d{2})_(\d{2})(?:_([0-9a-f]{16}))?$/.exec(id);
    if(!m) return null;
    const parts=[Number(m[1]),Number(m[2])-1,Number(m[3]),
        Number(m[4]),Number(m[5]),Number(m[6])] as const;
    // Новый id — UTC-момент; старый — локальное время создания задачи.
    const d=m[7]? new Date(Date.UTC(...parts)): new Date(...parts);
    return Number.isNaN(d.getTime())? null:d;
}

function formatDate(d: Date|null): string {
    if(!d) return '—';
    return formatDateShort(d.getFullYear(),d.getMonth()+1,d.getDate());
}

function latestDate(stats: TagStat[]): Date|null {
    let latest: Date|null=null;
    for(const s of stats) {
        if(!s.lastUsed) continue;
        if(!latest||s.lastUsed.getTime()>latest.getTime()) latest=s.lastUsed;
    }
    return latest;
}

function sharePercent(part: number,total: number): number {
    if(total<=0) return 0;
    return Math.round((part/total)*100);
}

function tagFontSize(count: number,max: number): number {
    if(max<=1) return 15;
    const t=Math.log(count)/Math.log(max);
    return Math.round(14+t*7);
}

const TagChip: React.FC<{
    item: TagStat;
    maxCount: number;
    kind: 'hashtag'|'label';
    onClick: () => void;
}> = ({item,maxCount,kind,onClick}) => {
    const size=tagFontSize(item.count,maxCount);
    return (
        <button
            type="button"
            className={`tag-catalog-chip ${kind}`}
            style={{
                fontSize: `${size}px`,
                padding: size>=19? '7px 13px':'5px 11px',
            }}
            title={t('lng_mentions_2',{tag:item.tag,count:item.count})}
            onClick={onClick}
        >
            <span className="tag-catalog-chip-name">{item.tag}</span>
            <span className="tag-catalog-chip-count">{item.count}</span>
        </button>
    );
};

const TagCloud: React.FC<Props>=({onSelectTag}) => {
    const {tasks}=useTasks();
    const [query,setQuery]=useState('');

    const {hashtags,labels}=useMemo(() => {
        const hMap=new Map<string,TagStat>();
        const lMap=new Map<string,TagStat>();
        const touch=(map: Map<string,TagStat>,tag: string,task: Task) => {
            const cur=map.get(tag)??{tag,count: 0,lastUsed: null};
            cur.count++;
            const d=lastUsedFromTaskId(task.id);
            if(d&&(!cur.lastUsed||d.getTime()>cur.lastUsed.getTime())) cur.lastUsed=d;
            map.set(tag,cur);
        };

        for(const t of tasks) {
            for(const hs of findHashtags(t.text)) {
                touch(hMap,t.text.slice(hs.start,hs.end),t);
            }
            for(const lb of splitLabels(t.extra1)) {
                if(lb) touch(lMap,'@'+lb,t);
            }
        }

        const sort=(map: Map<string,TagStat>) => {
            const arr=[...map.values()];
            arr.sort((a,b) => {
                if(a.count!==b.count) return b.count-a.count;
                return a.tag.toLocaleLowerCase().localeCompare(b.tag.toLocaleLowerCase());
            });
            return arr;
        };
        return {hashtags: sort(hMap),labels: sort(lMap)};
    },[tasks]);

    const q=query.trim().toLowerCase();
    const visibleHashtags=q? hashtags.filter((x) => x.tag.toLowerCase().includes(q)):hashtags;
    const visibleLabels=q? labels.filter((x) => x.tag.toLowerCase().includes(q)):labels;

    const hashtagMentions=hashtags.reduce((s,x) => s+x.count,0);
    const labelMentions=labels.reduce((s,x) => s+x.count,0);
    const totalMentions=hashtagMentions+labelMentions;
    const topTags=[...hashtags,...labels]
        .sort((a,b) => b.count-a.count||a.tag.localeCompare(b.tag))
        .slice(0,3);

    const maxHashtag=hashtags.reduce((m,x) => Math.max(m,x.count),0);
    const maxLabel=labels.reduce((m,x) => Math.max(m,x.count),0);

    return (
        <div className="tag-catalog">
            <header className="tag-catalog-head">
                <div>
                    <h1 className="tag-catalog-title">{t('lng_labels_hashtags_2')}</h1>
                    <div className="tag-catalog-subtitle">{t('lng_catalog_statistics')}</div>
                </div>
                <div className="tag-catalog-search">
                    <svg width="17" height="17" viewBox="0 0 24 24" fill="none"
                        stroke="currentColor" strokeWidth="2" strokeLinecap="round">
                        <circle cx="11" cy="11" r="7"></circle>
                        <line x1="16.5" y1="16.5" x2="21" y2="21"></line>
                    </svg>
                    <input
                        type="text"
                        value={query}
                        onChange={(e) => setQuery(e.target.value)}
                        placeholder={t('lng_search_labels_hashtags_2')}
                        aria-label={t('lng_search_labels_hashtags')}
                        autoComplete="off"
                        spellCheck={false}
                    />
                    {query&&(
                        <button type="button" className="tag-catalog-search-clear"
                            onClick={() => setQuery('')} title={t('lng_clear_search')}
                            aria-label={t('lng_clear_search')}>×</button>
                    )}
                </div>
            </header>

            <div className="tag-catalog-summary">
                <div className="tag-catalog-stat">
                    <div className="tag-catalog-stat-icon hashtag">#</div>
                    <div>
                        <div className="tag-catalog-stat-value">{hashtags.length}</div>
                        <div className="tag-catalog-stat-label">{t('lng_hashtags_2')}</div>
                    </div>
                </div>
                <div className="tag-catalog-stat">
                    <div className="tag-catalog-stat-icon label">@</div>
                    <div>
                        <div className="tag-catalog-stat-value">{labels.length}</div>
                        <div className="tag-catalog-stat-label">{t('lng_labels')}</div>
                    </div>
                </div>
                <div className="tag-catalog-stat">
                    <div className="tag-catalog-stat-icon neutral">
                        <svg width="18" height="18" viewBox="0 0 24 24" fill="none"
                            stroke="currentColor" strokeWidth="2" strokeLinecap="round">
                            <line x1="5" y1="20" x2="5" y2="12"></line>
                            <line x1="12" y1="20" x2="12" y2="6"></line>
                            <line x1="19" y1="20" x2="19" y2="10"></line>
                        </svg>
                    </div>
                    <div>
                        <div className="tag-catalog-stat-value">{totalMentions}</div>
                        <div className="tag-catalog-stat-label">{t('lng_mentions')}</div>
                    </div>
                </div>
                <div className="tag-catalog-most">
                    <div className="tag-catalog-most-label">{t('lng_most_frequent')}</div>
                    <div className="tag-catalog-most-list">
                        {topTags.length===0? (
                            <span className="tag-catalog-stat-label">{t('lng_none_yet')}</span>
                        ):topTags.map((t) => (
                            <button key={t.tag} type="button"
                                className={`tag-catalog-mini ${t.tag.startsWith('#')? 'hashtag':'label'}`}
                                onClick={() => onSelectTag(t.tag)}>
                                {t.tag} <span>{t.count}</span>
                            </button>
                        ))}
                    </div>
                </div>
            </div>

            <div className="tag-catalog-columns">
                <section className="tag-catalog-card">
                    <header className="tag-catalog-card-head">
                        <div className="tag-catalog-section-icon hashtag">#</div>
                        <h2 className="tag-catalog-section-title">{t('lng_hashtags')}</h2>
                        <span className="tag-catalog-section-count">{t('lng_hashtags_3',{count:hashtags.length})}</span>
                    </header>

                    {visibleHashtags.length===0? (
                        <div className="tag-catalog-empty">
                            {q? t('lng_nothing_found'):t('lng_no_hashtags_yet_add_tag_task_text')}
                        </div>
                    ):(
                        <div className="tag-catalog-cloud">
                            {visibleHashtags.map((h) => (
                                <TagChip key={h.tag} item={h} maxCount={maxHashtag}
                                    kind="hashtag" onClick={() => onSelectTag(h.tag)}/>
                            ))}
                        </div>
                    )}

                    <footer className="tag-catalog-card-footer">
                        <div className="tag-catalog-meter">
                            <div className="tag-catalog-meter-value">{sharePercent(hashtagMentions,totalMentions)}%</div>
                            <div className="tag-catalog-meter-label">{t('lng_of_all_mentions')}</div>
                        </div>
                        <div className="tag-catalog-last">
                            <div className="tag-catalog-meter-label">{t('lng_last_mention')}</div>
                            <div className="tag-catalog-last-date">{formatDate(latestDate(hashtags))}</div>
                        </div>
                    </footer>
                </section>

                <section className="tag-catalog-card">
                    <header className="tag-catalog-card-head">
                        <div className="tag-catalog-section-icon label">@</div>
                        <h2 className="tag-catalog-section-title">{t('lng_labels_2')}</h2>
                        <span className="tag-catalog-section-count">{t('lng_labels_3',{count:labels.length})}</span>
                    </header>

                    {visibleLabels.length===0? (
                        <div className="tag-catalog-empty">
                            {q? t('lng_nothing_found'):t('lng_no_labels_yet_add_label_task_labels_field')}
                        </div>
                    ):(
                        <div className="tag-catalog-cloud">
                            {visibleLabels.map((l) => (
                                <TagChip key={l.tag} item={l} maxCount={maxLabel}
                                    kind="label" onClick={() => onSelectTag(l.tag)}/>
                            ))}
                        </div>
                    )}

                    <footer className="tag-catalog-card-footer">
                        <div className="tag-catalog-meter">
                            <div className="tag-catalog-meter-value">{sharePercent(labelMentions,totalMentions)}%</div>
                            <div className="tag-catalog-meter-label">{t('lng_of_all_mentions')}</div>
                        </div>
                        <div className="tag-catalog-last">
                            <div className="tag-catalog-meter-label">{t('lng_last_mention')}</div>
                            <div className="tag-catalog-last-date">{formatDate(latestDate(labels))}</div>
                        </div>
                    </footer>
                </section>
            </div>
        </div>
    );
};

export default TagCloud;
