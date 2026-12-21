from profiles import *
def tooltest(n):
 data={'model':'muse-'+n,'temperature':0,'max_tokens':512,'messages':[{'role':'user','content':'Use the weather function to get the temperature in Ankara. Do not answer from memory.'}],'tools':[{'type':'function','function':{'name':'weather','description':'Return current temperature','parameters':{'type':'object','properties':{'city':{'type':'string'}},'required':['city']}}}],'tool_choice':'auto'}
 r=request(PANEL,'/v1/chat/completions',data,timeout=400)
 calls=r['choices'][0]['message'].get('tool_calls') or []
 report(('tool',n,[c['function'] for c in calls]))
if __name__=='__main__':tooltest(sys.argv[1])
