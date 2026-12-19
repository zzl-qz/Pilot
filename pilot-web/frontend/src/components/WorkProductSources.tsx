import type * as S from '../types/server.js';

function sourceHref(value: string) {
  try {
    const url = new URL(value);
    return ['http:', 'https:'].includes(url.protocol) && !url.username && !url.password ? url.href : null;
  } catch {
    return null;
  }
}

export function WorkProductSources({ sources }: Pick<S.WorkProductServiceProduct, 'sources'>) {
  return (
    <>
      <h3>引用来源</h3>
      {sources?.length ? (
        <ul className="work-sources">
          {sources.map((source) => {
            const href = sourceHref(source.url);
            return (
              <li key={source.url}>
                {href ? <a href={href} target="_blank" rel="noreferrer">{source.url}</a> : <span>{source.url}</span>}
                <small>{source.observedRead ? '有工具读取记录' : '未记录工具读取'}</small>
              </li>
            );
          })}
        </ul>
      ) : <p className="work-hint">此成果未附外部引用。</p>}
    </>
  );
}
